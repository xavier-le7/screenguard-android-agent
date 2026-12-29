package fr.sevenskies.screenguard.tracking

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import fr.sevenskies.screenguard.i18n.ScreenGuardI18n
import fr.sevenskies.screenguard.MainActivity
import fr.sevenskies.screenguard.network.ScreenGuardClient
import fr.sevenskies.screenguard.network.DnsVpnService
import fr.sevenskies.screenguard.storage.AgentStore
import fr.sevenskies.screenguard.storage.AppPolicyStore
import fr.sevenskies.screenguard.usage.AppUsageLedger
import fr.sevenskies.screenguard.enforcement.AppGroupPolicy
import fr.sevenskies.screenguard.storage.TrackingStatus
import fr.sevenskies.screenguard.usage.UsageLedger

/**
 * Explicitly user-started foreground screen-time monitor.
 * Uses Android's specialUse FGS rather than dataSync (Android 15 dataSync
 * has an execution-time cap). Samsung background restrictions may still
 * require manual "Unrestricted" battery settings.
 */
class TrackingService : Service(), ScreenGuardClient.Events {
    private fun loc(s: String): String = ScreenGuardI18n.text(this, s)
    private lateinit var store: AgentStore
    private lateinit var state: TrackingStatus
    private lateinit var ledger: UsageLedger
    private lateinit var appLedger: AppUsageLedger
    private lateinit var appPolicies: AppPolicyStore
    private lateinit var diagnostics: AgentDiagnostics
    private var client: ScreenGuardClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var receiverRegistered = false
    private var networkRegistered = false
    private var dnsStateReceiverRegistered = false
    private val dnsStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (running && intent?.action == DnsVpnService.ACTION_STATE_CHANGED) {
                // Version 0.10.18 server only applies capability flags on
                // the initial authenticated WebSocket hello.
                client?.refreshCapabilities()
            }
        }
    }
    private lateinit var connectivity: ConnectivityManager
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!running) return
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> {
                    runCatching {
                        if (ledger.hasPermission() && ledger.collect()) {
                            state.lastCollectionMillis = System.currentTimeMillis()
                        }
                    }.onFailure { state.message = "Reprise écran : collecte indisponible" }
                    sampleApps()
                    updateWarnings()
                    client?.refreshConnection()
                }
            }
        }
    }
    private var validatedNetwork: Network? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            // Only a genuinely new validated network bypasses backoff. Repeated
            // capability updates (metering, bandwidth, signal) do not.
            handler.post {
                if (!running) return@post
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (validatedNetwork != network) {
                        validatedNetwork = network
                        client?.refreshConnection(networkRecovered = true)
                    }
                } else if (validatedNetwork == network) validatedNetwork = null
            }
        }

        override fun onLost(network: Network) {
            handler.post { if (validatedNetwork == network) validatedNetwork = null }
        }
    }
    private val sample = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                if (ledger.collect()) {
                    state.lastCollectionMillis = System.currentTimeMillis()
                    updateWarnings()
                } else {
                    state.message = "Collecte indisponible : vérifier l'autorisation d'utilisation."
                }
            } catch (t: Exception) {
                state.message = "Collecte locale indisponible : " + t.javaClass.simpleName
            }
            if (running && ledger.hasPermission()) {
                sampleApps()
                if (appPolicies.pendingRequests().isNotEmpty()) client?.refreshConnection()
            }
            if (running) {
                ProtectionHealthReporter.check(this@TrackingService, state, ledger.hasPermission())
                handler.postDelayed(this, SAMPLE_INTERVAL_MILLIS)
            }
        }
    }

    private fun sampleApps() {
        if (!running || !state.trackingEnabled || !ledger.hasPermission()) return
        runCatching {
            appLedger.collect(appPolicies.config() ?: AppGroupPolicy.Config(emptyList(), null, emptySet()))
        }.onFailure {
            Log.w("ScreenGuardApps", "App usage sample unavailable", it)
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = AgentStore(this)
        state = TrackingStatus(this)
        ledger = UsageLedger(this)
        appLedger = AppUsageLedger(this)
        appPolicies = AppPolicyStore(this)
        diagnostics = AgentDiagnostics(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REQUEST_TIME || intent?.action == ACTION_REQUEST_APP) {
            if (!running) { stopSelf(); return START_NOT_STICKY }
            if (intent.action == ACTION_REQUEST_TIME) {
                val minutes = intent.getIntExtra("minutes", 0)
                val group = intent.getStringExtra("group_id")
                val validGroup = group == null || appPolicies.config()?.groups?.any {
                    it.id == group && it.builtin != "blocked" &&
                        (it.dailyLimits[java.time.LocalDate.now().dayOfWeek.value - 1] ?: 0) > 0
                } == true
                if (minutes in 1..60 && validGroup && state.currentTimeRequest()?.status != "pending")
                    client?.requestTime(minutes, group)
            } else {
                val id = intent.getStringExtra("app_id")
                if (id != null && appPolicies.pendingRequests().any { it.id == id })
                    client?.requestApp(id)
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            state.trackingEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (store.loadToken() == null || !ledger.hasPermission()) {
            state.message = "Appairage et accès aux statistiques requis."
            state.trackingEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            createNotificationChannel()
            startForeground(
                NOTIFICATION_ID, createNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            running = true
            state.trackingEnabled = true
            state.serviceRunning = true
            diagnostics.record(AgentDiagnostics.Event.TRACKING_STARTED)
            state.message = "Suivi démarré. Connexion au serveur..."
            runCatching {
                if (ledger.collect()) {
                    state.lastCollectionMillis = System.currentTimeMillis()
                }
            }.onFailure {
                state.message = "Statistiques indisponibles : " + it.javaClass.simpleName
            }
            sampleApps()
            client = ScreenGuardClient(
                store, this, { ledger.usageSnapshot() },
                { appLedger.snapshot() },
                { appLedger.foregroundApp() },
                appPolicies,
                { DnsVpnService.isActive(this) },
                { ledger.wireUsage() }
            )
            registerReceiver(dnsStateReceiver,
                IntentFilter(DnsVpnService.ACTION_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED)
            dnsStateReceiverRegistered = true
            client?.connect()
            // Screen-unlock triggers a refresh even after prolonged Doze.
            registerReceiver(wakeReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            connectivity = getSystemService(ConnectivityManager::class.java)
            runCatching {
                connectivity.registerDefaultNetworkCallback(networkCallback, handler)
                networkRegistered = true
            }.onFailure { state.message = "Réseau : rappel indisponible (" +
                it.javaClass.simpleName + ")" }
            handler.postDelayed(sample, SAMPLE_INTERVAL_MILLIS)
        }
        return START_STICKY
    }

    override fun status(text: String) {
        state.message = text
        // Never write the raw status: it can contain a hostname or error detail.
        when {
            text == "Serveur connecté — synchronisation active." ->
                diagnostics.record(AgentDiagnostics.Event.NETWORK_CONNECTED)
            text.startsWith("Hors ligne") || text.startsWith("Connexion interrompue") ->
                diagnostics.record(AgentDiagnostics.Event.NETWORK_INTERRUPTED)
        }
    }

    override fun diagnosticLogs(): List<String> {
        diagnostics.record(AgentDiagnostics.Event.FETCH_LOGS_REQUESTED)
        val events = diagnostics.snapshot(state, ledger.hasPermission())
        val summaries = listOf(
            runCatching { appLedger.diagnosticSummary() }
                .getOrDefault("apps_scan=diagnostic_unavailable"),
            runCatching { appLedger.diagnosticCounters() }
                .getOrDefault("usage_counters=diagnostic_unavailable"),
            DnsVpnService.diagnosticSummary(this),
            diagnostics.appSyncSummary()
        )
        // One health line + four aggregate summaries + 45 fixed-vocabulary events.
        return events.take(1) + summaries + events.drop(1).takeLast(45)
    }

    override fun appUsageSyncQueued(apps: Int, groups: Int) {
        diagnostics.recordAppSync(apps, groups)
    }

    override fun remaining(minutes: Int, enforce: String) {
        state.remainingMinutes = minutes
        state.enforce = enforce
        state.lastServerUpdateMillis = System.currentTimeMillis()
        state.message = "Serveur actif — quota reçu."
    }

    override fun policy(decision: fr.sevenskies.screenguard.protocol.ScreenGuardProtocol.RemainingDecision) {
        ledger.receivePass(decision.passRemainingSeconds)
        state.updateFromServer(decision, ledger.countedTodaySeconds())
        // Do not record high-frequency quota updates in the persistent ring.
        Log.i("ScreenGuardSync", "server policy=" + decision.enforce +
            " remaining_min=" + decision.minutes + " local_seconds=" + ledger.todaySeconds())
        state.message = "Serveur actif — décision : " + decision.enforce
        updateWarnings()
    }

    override fun warningThresholds(values: List<Int>) {
        state.setWarningThresholds(values)
    }

    override fun immediateLock() {
        diagnostics.record(AgentDiagnostics.Event.LOCK_REQUESTED)
        ledger.receivePass(null) // a new server lock must not leave the pass active
        state.updateFromServer(
            fr.sevenskies.screenguard.protocol.ScreenGuardProtocol.RemainingDecision(
                0, "lock", null
            ), ledger.countedTodaySeconds()
        )
        state.message = "Verrouillage immédiat demandé par le serveur."
        updateWarnings()
    }

    override fun parentMessage(
        message: fr.sevenskies.screenguard.protocol.ScreenGuardProtocol.ParentMessage
    ) {
        handler.post {
            if (!running) return@post
            diagnostics.record(AgentDiagnostics.Event.PARENT_NOTIFICATION_RECEIVED)
            runCatching {
                val delivered = ParentMessageNotifier.show(this, message)
                state.message = if (delivered)
                    "Message parental reçu : notification affichée."
                else "Message parental reçu, mais les notifications Android sont désactivées."
                // Deliberately do not log, upload or save the actual message body.
            }.onFailure {
                state.message = "Message parental reçu : notifications indisponibles."
                Log.w("ScreenGuardMessage", "Notification unavailable", it)
            }
        }
    }

    override fun updateRequested() {
        handler.post {
            if (!running) return@post
            val notifications = getSystemService(NotificationManager::class.java)
            val channel = "screen_guard_updates"
            notifications.createNotificationChannel(NotificationChannel(
                channel, "Mises à jour ScreenGuard", NotificationManager.IMPORTANCE_HIGH
            ))
            val destination = Intent(Intent.ACTION_VIEW,
                Uri.parse("https://github.com/xavier-le7/screenguard-android-agent/releases/latest"))
            val open = PendingIntent.getActivity(
                this, 22, destination,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            notifications.notify(2205, Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Mise à jour de ScreenGuard Android")
                .setContentText("Une mise à jour a été demandée par le serveur. " +
                    "Installation manuelle requise sur Android.")
                .setContentIntent(open)
                .setAutoCancel(true).build())
        }
    }

    override fun unpaired() {
        ledger.receivePass(null)
        appPolicies.clear()
        diagnostics.record(AgentDiagnostics.Event.AGENT_UNPAIRED)
        state.restrictionsEnabled = false
        state.trackingEnabled = false
        stopSelf()
    }

    override fun paired() { /* Pairing happens in the parent bootstrap UI. */ }

    override fun onDestroy() {
        if (::diagnostics.isInitialized) diagnostics.record(AgentDiagnostics.Event.TRACKING_STOPPED)
        running = false
        handler.removeCallbacks(sample)
        if (dnsStateReceiverRegistered) {
            unregisterReceiver(dnsStateReceiver)
            dnsStateReceiverRegistered = false
        }
        if (receiverRegistered) {
            unregisterReceiver(wakeReceiver)
            receiverRegistered = false
        }
        if (networkRegistered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            networkRegistered = false
        }
        client?.close()
        client = null
        state.serviceRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Warn once per crossed threshold, not on every 30-second heartbeat. */
    private fun updateWarnings() {
        // A parental pause preserves time; never announce "time exhausted".
        if (!state.restrictionsEnabled || state.parentLockActive() || state.passRemainingSeconds() > 0) return
        val result = state.policyAt(ledger.todaySeconds())
        if (result.mode != fr.sevenskies.screenguard.enforcement.EnforcementPolicy.Mode.WARN &&
            result.mode != fr.sevenskies.screenguard.enforcement.EnforcementPolicy.Mode.LOCK) return

        val crossed = when (result.mode) {
            fr.sevenskies.screenguard.enforcement.EnforcementPolicy.Mode.LOCK -> 0
            else -> state.warningThresholds()
                .filter { it > 0 && (result.secondsRemaining ?: Long.MAX_VALUE) <= it * 60L }
                .minOrNull() ?: 15
        }
        if (crossed >= state.lastWarnedThreshold) return
        state.lastWarnedThreshold = crossed

        val manager = getSystemService(NotificationManager::class.java)
        val warningChannel = if (crossed <= 5) "screen_guard_critical_alerts" else "screen_guard_alerts"
        manager.createNotificationChannel(NotificationChannel(
            warningChannel, loc("Avertissements ScreenGuard") +
                if (crossed <= 5) " (≤ 5 min)" else "", NotificationManager.IMPORTANCE_HIGH
        ))
        val text = if (crossed == 0) {
            loc("Le temps autorisé est terminé : applications limitées.")
        } else {
            resources.getQuantityString(fr.sevenskies.screenguard.R.plurals.screen_time_remaining, crossed, crossed)
        }
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(2202, Notification.Builder(this, warningChannel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("ScreenGuard — " + store.child)
            .setContentText(text)
            .setContentIntent(launch)
            .setAutoCancel(true)
            .build())
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, loc("Surveillance ScreenGuard"),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = loc("Comptabilisation du temps d'écran et synchronisation des quotas.")
        })
    }

    private fun createNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle(loc("ScreenGuard — comptage en cours"))
            .setContentText(loc("Le temps d'utilisation est suivi et synchronisé."))
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val ACTION_START = "fr.sevenskies.screenguard.START_TRACKING"
        const val ACTION_STOP = "fr.sevenskies.screenguard.STOP_TRACKING"
        const val ACTION_REQUEST_TIME = "fr.sevenskies.screenguard.REQUEST_TIME"
        const val ACTION_REQUEST_APP = "fr.sevenskies.screenguard.REQUEST_APP"
        private const val CHANNEL_ID = "screen_guard_tracking"
        private const val NOTIFICATION_ID = 2201
        private const val SAMPLE_INTERVAL_MILLIS = 10_000L
    }
}
