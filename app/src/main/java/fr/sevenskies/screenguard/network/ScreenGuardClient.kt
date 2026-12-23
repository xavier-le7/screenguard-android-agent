package fr.sevenskies.screenguard.network

import fr.sevenskies.screenguard.BuildConfig
import fr.sevenskies.screenguard.protocol.ScreenGuardProtocol
import fr.sevenskies.screenguard.storage.AgentStore
import fr.sevenskies.screenguard.storage.AppPolicyStore
import fr.sevenskies.screenguard.enforcement.AppGroupPolicy
import fr.sevenskies.screenguard.usage.AppUsageLedger
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import android.os.SystemClock
import java.net.URI
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Compatible with upstream ScreenGuard v0.10.18 (backward-compatible messages).
 * Usage snapshots are cumulative (server MAX reconciliation); heartbeat
 * ALWAYS reports zero active seconds to prevent a separate additive charge.
 */
class ScreenGuardClient(
    private val store: AgentStore,
    private val events: Events,
    private val usageSnapshot: (() -> Map<String, Long>)? = null,
    private val appUsageSnapshot: (() -> AppUsageLedger.Snapshot)? = null,
    private val currentForeground: (() -> AppGroupPolicy.App?)? = null,
    private val policyStore: AppPolicyStore? = null,
    private val webFilterRunning: (() -> Boolean)? = null,
    private val wireUsage: (() -> fr.sevenskies.screenguard.usage.UsageLedger.WireUsage)? = null
) {
    interface Events {
        fun status(text: String)
        fun paired()
        fun remaining(minutes: Int, enforce: String)
        fun policy(decision: ScreenGuardProtocol.RemainingDecision) {
            remaining(decision.minutes, decision.enforce)
        }
        fun warningThresholds(values: List<Int>) {}
        fun immediateLock() {}
        fun unpaired() {}
        /** Redacted agent-owned events for upstream fetch_logs; never Android system logcat. */
        fun diagnosticLogs(): List<String> = emptyList()
        /** Upstream update_agent cannot silently install APKs on Android. */
        fun updateRequested() {}
        /** WebSocket write queued; the upstream wire protocol has no ACK. */
        fun appUsageSyncQueued(apps: Int, groups: Int) {}
        /** A message from a parent, delivered only if this agent is online. */
        fun parentMessage(message: ScreenGuardProtocol.ParentMessage) {}
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // ScreenGuard responds to control pings with a pong and JSON pong.
        // OkHttp cancels a socket that misses a matching transport pong.
        .pingInterval(ReconnectBackoff.PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var connected = false
    @Volatile private var lastInboundElapsed = 0L
    @Volatile private var lastAttemptElapsed = 0L
    @Volatile private var connectedAtElapsed = 0L
    @Volatile private var nextRetryEligibleElapsed = 0L
    private var heartbeatTask: ScheduledFuture<*>? = null
    private var watchdogTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    @Volatile private var retry = 0
    private val requestedApps = mutableSetOf<String>()

    fun pair(url: String, child: String) {
        check(!closed)
        val endpoint = validateEndpoint(url)
        store.serverUrl = endpoint
        store.child = child
        val code = ScreenGuardProtocol.newPairingCode()
        events.status("Appairage demandé. Saisir dans ScreenGuard : $code (5 min)")
        resetSocket()

        val request = Request.Builder().url(endpoint).build()
        val hostname = hostname()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(ScreenGuardProtocol.pairingRequest(store.machineId, hostname, code))
                events.status("Code à saisir dans ScreenGuard : $code (5 min)")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val message = ScreenGuardProtocol.parse(text)
                    if (message.type == "pairing_accepted") {
                        store.saveToken(message.requirePayload().getString("auth_token"))
                        events.status("Appairage accepté ; activer le suivi sur la tablette.")
                        webSocket.close(1000, "pairing accepted")
                        events.paired()
                    }
                }.onFailure { events.status("Erreur d'appairage : " + it.message) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) events.status("Appairage impossible : " + (response?.code ?: "") + " " + t.message)
            }
        })
        socket = ws
        scheduler.schedule({
            if (!closed && socket === ws && store.loadToken() == null) {
                ws.close(1000, "pairing timed out")
                events.status("Appairage expiré : recommencer pour générer un code.")
            }
        }, 300, TimeUnit.SECONDS)
    }

    fun connect() {
        if (!closed) scheduler.execute {
            if (!closed) {
                reconnectTask?.cancel(false)
                connectSocket()
            }
        }
    }

    /**
     * Called by the active foreground service on validated network recovery
     * or screen unlock. No new socket if we still receive server responses.
     * This is also safe while offline: the persisted usage total is NOT
     * deleted, and retransmitting usage_sync is idempotent.
     */
    fun refreshConnection(networkRecovered: Boolean = false) {
        if (closed) return
        scheduler.execute {
            if (closed || store.loadToken() == null) return@execute
            val current = socket
            if (connected && current != null) {
                val noReply = SystemClock.elapsedRealtime() - lastInboundElapsed >=
                    ReconnectBackoff.READ_TIMEOUT_MILLIS
                if (!noReply) {
                    runCatching { sendQuotaSnapshot(current) }.onSuccess {
                        return@execute
                    }
                }
                // Stale connection: reconnect rather than enqueue indefinitely.
                failConnection(current, "Hors ligne — utilisation enregistrée localement.")
            }
            // Do not repeatedly cancel a still pending TLS/WebSocket handshake.
            if (socket != null && !connected) return@execute
            val now = SystemClock.elapsedRealtime()
            // Normal wake/usage refresh must respect the exponential backoff.
            // A validated network transition may retry sooner (still at most
            // once every 10 seconds) to recover promptly after Wi-Fi roaming.
            if (now - lastAttemptElapsed >= 10_000L &&
                ReconnectBackoff.mayRefresh(
                    now, nextRetryEligibleElapsed, networkRecovered
                )) {
                reconnectTask?.cancel(false)
                if (networkRecovered) retry = 0
                connectSocket()
            }
        }
    }

    /**
     * ScreenGuard 0.10.18 persists 'web_filter_available' from agent_hello
     * ONLY on initial WebSocket connection. A subsequent agent_hello on the
     * same socket updates version but NOT capabilities. Force an authenticated
     * reconnect whenever our VPN starts/stops.
     */
    fun refreshCapabilities() {
        if (closed) return
        scheduler.execute {
            if (closed || store.loadToken() == null) return@execute
            reconnectTask?.cancel(false)
            connectSocket()
        }
    }

    private fun onSocketEvent(webSocket: WebSocket, action: () -> Unit) {
        if (closed) return
        // WebSocket callbacks and reconnect/refresh timers share one executor.
        // This also ensures socket assignment happens before onOpen is processed.
        try {
            scheduler.execute { if (!closed && socket === webSocket) action() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Client closed between receiving a callback and scheduling it.
        }
    }

    private fun connectSocket() {
        if (closed) return
        val token = store.loadToken()
        if (token.isNullOrBlank()) {
            events.status("Aucun jeton valide : appairer cette tablette.")
            return
        }
        val endpoint = validateEndpoint(store.serverUrl)
        resetSocket()
        lastAttemptElapsed = SystemClock.elapsedRealtime()
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $token")
            .build()

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onSocketEvent(webSocket) {
                    // Short-lived authenticated WebSockets do not prove the
                    // server accepted the agent. Do not reset the retry stage.
                    val now = SystemClock.elapsedRealtime()
                    connectedAtElapsed = now
                    nextRetryEligibleElapsed = 0L
                    requestedApps.clear()
                    lastInboundElapsed = now
                    runCatching {
                        // Hello must be the first application message. No refresh
                        // or heartbeat can interleave with these queued sends.
                        check(webSocket.send(ScreenGuardProtocol.agentHello(
                            store.machineId, hostname(), TimeZone.getDefault().id,
                            BuildConfig.VERSION_NAME,
                            buildList {
                                if (appUsageSnapshot != null) add("app_usage")
                                if (wireUsage != null) add("pass")
                                if (wireUsage != null) add("time_request")
                                if (webFilterRunning?.invoke() == true) add("web_filter")
                            }
                        ))) { "agent_hello was not queued" }
                        check(webSocket.send(ScreenGuardProtocol.userListUpdate(store.child))) {
                            "user_list_update was not queued"
                        }
                        connected = true
                        sendQuotaSnapshot(webSocket)
                    }.onFailure {
                        failConnection(webSocket, "Hors ligne — synchronisation interrompue.")
                        return@onSocketEvent
                    }
                    events.status("Serveur connecté — synchronisation active.")
                    heartbeatTask?.cancel(false)
                    heartbeatTask = scheduler.scheduleAtFixedRate({
                        if (!closed && socket === webSocket && connected) {
                            runCatching { sendQuotaSnapshot(webSocket) }.onFailure {
                                failConnection(webSocket, "Hors ligne — synchronisation interrompue.")
                            }
                        }
                    }, 30, 30, TimeUnit.SECONDS)
                    watchdogTask?.cancel(false)
                    watchdogTask = scheduler.scheduleAtFixedRate({
                        if (!closed && socket === webSocket && connected &&
                            SystemClock.elapsedRealtime() - lastInboundElapsed >=
                                ReconnectBackoff.READ_TIMEOUT_MILLIS) {
                            failConnection(webSocket, "Hors ligne — le serveur ne répond plus.")
                        }
                    }, ReconnectBackoff.PING_INTERVAL_SECONDS,
                        ReconnectBackoff.PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                onSocketEvent(webSocket) {
                    runCatching {
                        val message = ScreenGuardProtocol.parse(text)
                        lastInboundElapsed = SystemClock.elapsedRealtime()
                        when (message.type) {
                            "pong" -> Unit // Transport still alive; not proof quota was updated.
                            "remaining_update" -> {
                                policyStore?.applyRemaining(message)
                                val value = ScreenGuardProtocol.remainingForLocalUser(message)
                                if (value != null) {
                                    events.policy(value)
                                } else {
                                    events.status("Connecté : quota indisponible pour UID " +
                                        ScreenGuardProtocol.LOCAL_UID)
                                }
                            }
                            "config_push" -> {
                                policyStore?.applyConfig(message)
                                ScreenGuardProtocol.warningThresholds(message)?.let {
                                    events.warningThresholds(it)
                                }
                            }
                            "update_agent" -> {
                                events.updateRequested()
                            }
                            "fetch_logs" -> {
                                // This socket is authenticated with the paired agent token.
                                // No arbitrary file reads, system logcat or remote commands.
                                val lines = events.diagnosticLogs()
                                check(webSocket.send(ScreenGuardProtocol.logResponse(lines))) {
                                    "Unable to queue log_response"
                                }
                            }
                            "config_reload" -> {
                                webSocket.close(1000, "reload configuration")
                            }
                            "lock_now" -> {
                                if (message.requirePayload()
                                        .optInt("local_uid", -1) == ScreenGuardProtocol.LOCAL_UID) {
                                    events.immediateLock()
                                }
                            }
                            "unpair" -> {
                                policyStore?.clear()
                                store.clearToken()
                                events.unpaired()
                                events.status("Agent dissocié par le serveur.")
                                resetSocket()
                            }
                            "notify_user" -> {
                                ScreenGuardProtocol.parentMessageForLocalUser(message)?.let {
                                    events.parentMessage(it)
                                }
                            }
                            else -> Unit
                        }
                    }.onFailure { events.status("Message non reconnu : " + it.message) }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onSocketEvent(webSocket) {
                    // A transport/connect failure is capped at 30 s; a server
                    // rejecting the handshake or closing after hello backs off.
                    val unreachable = connectedAtElapsed == 0L && response == null
                    failConnection(webSocket, "Hors ligne — utilisation enregistrée localement.",
                        connectFailed = unreachable)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                onSocketEvent(webSocket) {
                    failConnection(webSocket, "Connexion interrompue — reconnexion automatique.")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onSocketEvent(webSocket) {
                    failConnection(webSocket, "Connexion interrompue — reconnexion automatique.")
                }
            }
        })
        socket = ws
    }

    fun requestTime(minutes: Int, groupId: String? = null) {
        if (closed) return
        scheduler.execute {
            val ws = socket
            if (!closed && connected && ws != null &&
                runCatching { ws.send(ScreenGuardProtocol.timeRequest(minutes, groupId)) }.getOrDefault(false)) {
                events.status("Demande de temps envoyée : attendre la réponse du serveur.")
            } else {
                events.status("Demande non envoyée : serveur hors ligne.")
            }
        }
    }

    fun requestApp(id: String) {
        if (closed) return
        scheduler.execute {
            // Explicit child action may re-ask a previously denied app.
            requestedApps.remove(id)
            socket?.takeIf { connected }?.let { ws ->
                runCatching { sendQuotaSnapshot(ws) }.onFailure {
                    failConnection(ws, "Hors ligne — utilisation enregistrée localement.")
                }
            }
        }
    }

    private fun sendQuotaSnapshot(ws: WebSocket) {
        // The server MAX-merges these daily totals: resending is idempotent.
        val wire = wireUsage?.invoke()
        val snapshot = wire?.total ?: usageSnapshot?.invoke().orEmpty()
        if (snapshot.isNotEmpty()) {
            if (!ws.send(ScreenGuardProtocol.usageSync(snapshot, wire?.pass.orEmpty()))) {
                throw IllegalStateException("usage_sync was not queued")
            }
        }
        appUsageSnapshot?.invoke()?.let { snapshot ->
            // Upstream uses MAX upserts; re-sending is safe after lost ACK/reconnect.
            // Chunk per 200 entries to avoid oversized WebSocket frames.
            val apps = snapshot.apps.map {
                ScreenGuardProtocol.AppUsage(it.date, it.app.id, it.app.displayName,
                    it.app.categories, it.seconds)
            }
            val groups = snapshot.groups.map {
                ScreenGuardProtocol.GroupUsage(it.date, it.groupId, it.seconds)
            }
            if (apps.isEmpty()) {
                if (groups.isNotEmpty() && !ws.send(ScreenGuardProtocol.appUsageSync(emptyList(), groups)))
                    throw IllegalStateException("group usage sync not queued")
            } else {
                apps.chunked(200).forEachIndexed { index, chunk ->
                    if (!ws.send(ScreenGuardProtocol.appUsageSync(chunk, if (index == 0) groups else emptyList())))
                        throw IllegalStateException("app usage sync not queued")
                }
            }
            if (apps.isNotEmpty() || groups.isNotEmpty())
                events.appUsageSyncQueued(apps.size, groups.size)
            policyStore?.pendingRequests()?.forEach { pending ->
                if (pending.id !in requestedApps &&
                    ws.send(ScreenGuardProtocol.appRequest(
                        pending.id, pending.displayName, pending.categories))) {
                    requestedApps.add(pending.id)
                    policyStore?.markRequestQueued(pending.id)
                }
            }
        }
        // Screen time is sent only through cumulative usage_sync. Never charge twice.
        if (!ws.send(ScreenGuardProtocol.quotaHeartbeat())) {
            throw IllegalStateException("heartbeat was not queued")
        }
    }

    private fun failConnection(ws: WebSocket, status: String, connectFailed: Boolean = false) {
        if (closed || socket !== ws) return
        // Invalidate before cancel so a second OkHttp callback cannot
        // advance retry again or cancel a newer connection.
        socket = null
        connected = false
        ws.cancel()
        events.status(status)
        scheduleReconnect(connectFailed)
    }

    private fun scheduleReconnect(connectFailed: Boolean = false) {
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        watchdogTask?.cancel(false)
        watchdogTask = null
        if (closed || store.loadToken() == null) return
        reconnectTask?.cancel(false)
        val now = SystemClock.elapsedRealtime()
        val uptime = if (connectedAtElapsed > 0L) {
            (now - connectedAtElapsed).coerceAtLeast(0L)
        } else 0L
        val wasShortSession = connectedAtElapsed > 0L &&
            uptime < ReconnectBackoff.STABLE_AFTER_MILLIS
        val decision = ReconnectBackoff.afterDisconnect(retry, uptime, connectFailed)
        retry = decision.nextIndex
        connectedAtElapsed = 0L
        nextRetryEligibleElapsed = now + decision.delaySeconds * 1_000L
        if (wasShortSession) {
            // Do not include URLs, identifiers or bearer tokens in status.
            events.status("Session distante courte : nouvelle tentative différée.")
        }
        reconnectTask = scheduler.schedule({
            if (!closed) connectSocket()
        }, decision.delaySeconds, TimeUnit.SECONDS)
    }

    private fun hostname(): String = "Android-" + store.child

    private fun resetSocket() {
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        watchdogTask?.cancel(false)
        watchdogTask = null
        // Explicit capability reconnect after a stable session resets any
        // penalty from earlier failed handshakes.
        if (connectedAtElapsed > 0L &&
            SystemClock.elapsedRealtime() - connectedAtElapsed >=
                ReconnectBackoff.STABLE_AFTER_MILLIS) {
            retry = 0
        }
        connectedAtElapsed = 0L
        val previous = socket
        socket = null
        connected = false
        previous?.close(1000, "restart")
    }

    fun close() {
        if (closed) return
        closed = true
        reconnectTask?.cancel(false)
        resetSocket()
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        fun validateEndpoint(url: String): String {
            val cleaned = url.trim()
            val parsed = URI(cleaned)
            require(parsed.scheme == "wss" && parsed.host != null &&
                parsed.path == "/ws" && parsed.userInfo == null &&
                parsed.fragment == null && parsed.query == null) {
                "Adresse invalide : utiliser wss://hôte/ws."
            }
            return cleaned
        }
    }
}
