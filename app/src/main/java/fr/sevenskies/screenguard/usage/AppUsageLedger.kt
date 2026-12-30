package fr.sevenskies.screenguard.usage

import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import fr.sevenskies.screenguard.enforcement.AppGroupPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/**
 * Foreground Android app accounting. One resumed app accrues time while the
 * screen is interactive and unlocked. Raw Android usage events never leave
 * this process. Per-date cumulative totals survive restarts and reconnects.
 *
 * Separate checkpoint from UsageLedger (whole-device time) prevents any
 * change to existing screen quotas or double-counting their heartbeats.
 */
class AppUsageLedger(private val context: Context) {
    data class Total(val date: String, val app: AppGroupPolicy.App, val seconds: Long)
    data class GroupTotal(val date: String, val groupId: String, val seconds: Long)
    data class Snapshot(val apps: List<Total>, val groups: List<GroupTotal>)

    private val prefs = context.getSharedPreferences("screen_guard_app_usage", Context.MODE_PRIVATE)
    private val usage = context.getSystemService(UsageStatsManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val users = context.getSystemService(UserManager::class.java)
    private val zone get() = ZoneId.systemDefault()

    fun collect(config: AppGroupPolicy.Config): Boolean = synchronized(LOCK) {
        if (!UsageLedger(context).hasPermission() || !users.isUserUnlocked) {
            saveScan("permission_or_unlock_unavailable", 0, 0, false)
            return@synchronized false
        }
        val clockNow = System.currentTimeMillis()
        val boundary = UsageLedger(context).appAccountingBoundary()
        val passIntervals = boundary.passIntervals
        // Do not attribute group usage beyond the atomically settled pass boundary.
        val now = if ((passIntervals.isNotEmpty() || boundary.passActive) && boundary.checkpoint > 0)
            minOf(clockNow, boundary.checkpoint) else clockNow
        val anchor = clockNow - SystemClock.elapsedRealtime()
        val old = prefs.getLong("checkpoint", 0)
        if (now < old && now < clockNow) {
            // The screen collector has not caught up to the app checkpoint yet.
            saveScan("waiting_for_pass_boundary", 0, 0, false)
            return@synchronized false
        }
        if (now == old) return@synchronized true
        val priorAnchor = prefs.getLong("boot_anchor", 0)
        val dayStart = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
        val plan = AppCollectionPolicy.replay(now, old, anchor, priorAnchor, dayStart)
        val bootstrap = !plan.restoreActivities
        val queryFrom = plan.from
        val events = if (queryFrom < now) runCatching { usage.queryEvents(queryFrom, now) }.getOrNull()
            else null
        if (queryFrom < now && events == null) {
            saveScan("events_unavailable", 0, 0, bootstrap)
            return@synchronized false
        }
        // Existing cumulative totals are never replaced on a reboot or partial replay.
        val apps = parseTotals("apps")
        val groups = parseTotals("groups")
        val blocked = OverlayUsageGate.snapshot(context, now)
        val foreground = ForegroundActivities(if (plan.restoreActivities) readActivities() else emptyList())
        var interactive = if (plan.restoreActivities) prefs.getBoolean("interactive", false) else false
        var unlocked = if (plan.restoreActivities) prefs.getBoolean("unlocked", false) else false
        var screenEvidence = plan.restoreActivities
        var lockEvidence = plan.restoreActivities
        var cursor = queryFrom
        var eventCount = 0
        var resumedCount = 0
        var lastActivityEventAt = queryFrom
        val event = UsageEvents.Event()
        fun credit(until: Long) {
            val pkg = foreground.packageName
            if (until > cursor && interactive && unlocked && pkg != null && eligible(pkg)) {
                val id = AppGroupPolicy.appId(pkg)
                if (id != null) {
                    val app = info(pkg)
                    val group = AppGroupPolicy.assign(config, app)
                    UsageExclusions.forEachAllowed(cursor, until, blocked) { from, to ->
                        addInterval(apps, id, from, to)
                        group?.let { g ->
                            UsageExclusions.forEachAllowed(from, to, passIntervals) { a, b ->
                                addInterval(groups, g.id, a, b)
                            }
                        }
                    }
                }
            }
            cursor = until
        }
        while (events != null && events.hasNextEvent()) {
            events.getNextEvent(event)
            eventCount++
            val time = event.timeStamp.coerceIn(cursor, now)
            credit(time)
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    event.packageName?.let { foreground.resume(it, event.className) }
                    lastActivityEventAt = time
                    resumedCount++
                    // Infer only missing initial state; never override explicit lock/screen events.
                    if (plan.inferInitialState && !screenEvidence) {
                        interactive = true
                        screenEvidence = true
                    }
                    if (plan.inferInitialState && !lockEvidence) {
                        unlocked = true
                        lockEvidence = true
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    event.packageName?.let { foreground.pause(it, event.className) }
                    lastActivityEventAt = time
                }
                UsageEvents.Event.SCREEN_INTERACTIVE -> { interactive = true; screenEvidence = true }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> { interactive = false; screenEvidence = true }
                UsageEvents.Event.KEYGUARD_HIDDEN -> { unlocked = true; lockEvidence = true }
                UsageEvents.Event.KEYGUARD_SHOWN -> { unlocked = false; lockEvidence = true }
                UsageEvents.Event.DEVICE_SHUTDOWN, UsageEvents.Event.DEVICE_STARTUP -> {
                    foreground.clear()
                    interactive = false
                    unlocked = false
                    screenEvidence = event.eventType == UsageEvents.Event.DEVICE_SHUTDOWN
                    lockEvidence = screenEvidence
                }
            }
        }
        credit(now)
        // Window evidence is best effort, only local and only for the next
        // interval. Never retroactively fill an unobserved app or charge an overlay.
        val observation = foregroundObservation
        if (power.isInteractive && !keyguard.isKeyguardLocked &&
            observation != null && observation.at >= lastActivityEventAt &&
            now - observation.at in 0L..3_000L) {
            foreground.observe(observation.pkg)
        }
        checkpoint(now, anchor, foreground, power.isInteractive,
            !keyguard.isKeyguardLocked, apps, groups)
        val prefix = LocalDate.now(zone).toString() + "|"
        saveScan(if (apps.keys.none { it.startsWith(prefix) }) "no_app_intervals" else "ok",
            eventCount, resumedCount, bootstrap)
        true
    }

    /** Separate from screen-time freshness: this is the last committed app checkpoint. */
    fun lastCheckpointMillis(): Long = synchronized(LOCK) {
        prefs.getLong("checkpoint", 0L)
    }

    private fun readActivities(): List<ForegroundActivities.Activity> {
        val raw = prefs.getString("foreground_activities", null)
        // Upgrade from RC1: seed the previously stored package until the next real event.
        if (raw == null) return prefs.getString("foreground", null)?.let {
            listOf(ForegroundActivities.Activity(it, null))
        }.orEmpty()
        val items = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return (0 until items.length()).mapNotNull { i ->
            val item = items.optJSONObject(i) ?: return@mapNotNull null
            val pkg = item.optString("pkg").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ForegroundActivities.Activity(pkg, item.optString("cls").takeIf { it.isNotBlank() })
        }
    }

    /**
     * Safe counters for server-initiated fetch_logs. Never expose app names,
     * package names, URLs, credentials or actual usage events.
     */
    fun diagnosticSummary(): String = synchronized(LOCK) {
        val day = LocalDate.now(zone).toString() + "|"
        val today = parseTotals("apps").filterKeys { it.startsWith(day) }
        val seconds = today.values.sumOf { it / 1000L }
        "apps_scan=" + prefs.getString("scan_status", "never") +
            " events=" + prefs.getInt("scan_events", 0) +
            " resumed=" + prefs.getInt("scan_resumed", 0) +
            " bootstrap=" + prefs.getBoolean("scan_bootstrap", false) +
            " app_count=" + today.size +
            " today_seconds=" + seconds +
            " last_scan_ms=" + prefs.getLong("scan_at", 0L)
    }

    fun diagnosticCounters(): String = synchronized(LOCK) {
        val prefix = LocalDate.now(zone).toString() + "|"
        val app = parseTotals("apps").filterKeys { it.startsWith(prefix) }.values.sum() / 1000L
        val groups = parseTotals("groups").filterKeys { it.startsWith(prefix) }.values.sum() / 1000L
        val checkpoint = prefs.getLong("checkpoint", 0L)
        "usage_today_screen_s=" + UsageLedger(context).todaySeconds() +
            " app_s=" + app + " group_s=" + groups +
            " app_checkpoint_ms=" + checkpoint +
            " app_fresh=" + AppCollectionPolicy.fresh(System.currentTimeMillis(), checkpoint)
    }

    private fun saveScan(result: String, eventCount: Int, resumedCount: Int,
                         bootstrap: Boolean) {
        prefs.edit()
            .putString("scan_status", result)
            .putInt("scan_events", eventCount)
            .putInt("scan_resumed", resumedCount)
            .putBoolean("scan_bootstrap", bootstrap)
            .putLong("scan_at", System.currentTimeMillis())
            .apply()
    }

    fun snapshot(): Snapshot = synchronized(LOCK) {
        val appTotals = parseTotals("apps")
        val groupTotals = parseTotals("groups")
        Snapshot(
            appTotals.entries.asSequence().mapNotNull { (key, millis) ->
                val parts = key.split("|", limit = 2)
                if (parts.size != 2 || millis < 1000L) null else {
                    val pkg = parts[1].removePrefix("desktop:android.")
                    Total(parts[0], info(pkg), millis / 1000L)
                }
            }.sortedWith(compareBy({ it.date }, { it.app.id })).take(MAX_RECORDS).toList(),
            groupTotals.entries.asSequence().mapNotNull { (key, millis) ->
                val parts = key.split("|", limit = 2)
                if (parts.size != 2 || millis < 1000L) null else GroupTotal(parts[0], parts[1], millis / 1000L)
            }.sortedWith(compareBy({ it.date }, { it.groupId })).take(MAX_RECORDS).toList()
        )
    }

    /** The last active package, for an unknown-app approval request. */
    fun foregroundApp(): AppGroupPolicy.App? = synchronized(LOCK) {
        if (!power.isInteractive || keyguard.isKeyguardLocked) return@synchronized null
        val pkg = prefs.getString("foreground", null) ?: return@synchronized null
        if (!eligible(pkg)) null else info(pkg)
    }

    fun todayGroupSeconds(): Map<String, Long> = synchronized(LOCK) {
        groupSecondsForDay(LocalDate.now(zone))
    }

    data class GroupReading(val seconds: Map<String, Long>, val checkpointMillis: Long)

    /** Read counters and their checkpoint under one lock, without collecting usage. */
    fun dashboardGroupReading(day: LocalDate): GroupReading? = synchronized(LOCK) {
        val checkpoint = prefs.getLong("checkpoint", 0L)
        if (checkpoint <= 0L ||
            java.time.Instant.ofEpochMilli(checkpoint).atZone(zone).toLocalDate() != day)
            return@synchronized null
        GroupReading(groupSecondsForDay(day), checkpoint)
    }

    private fun groupSecondsForDay(day: LocalDate): Map<String, Long> {
        val prefix = day.toString() + "|"
        return parseTotals("groups").filterKeys { it.startsWith(prefix) }
            .mapKeys { it.key.substringAfter('|') }.mapValues { it.value / 1000L }
    }

    fun info(pkg: String): AppGroupPolicy.App {
        val id = AppGroupPolicy.appId(pkg) ?: ""
        val application = runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.getOrNull()
        val name = runCatching {
            application?.loadLabel(context.packageManager)?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }?.take(128) ?: pkg.take(128)
        val categories = mutableListOf<String>()
        if (application?.category == ApplicationInfo.CATEGORY_GAME) categories.add("Game")
        if (pkg in BROWSERS) categories.add("WebBrowser")
        return AppGroupPolicy.App(id, name, categories)
    }

    private fun eligible(pkg: String): Boolean {
        if (pkg == context.packageName || pkg.isBlank()) return false
        if (pkg == "android" || pkg in NON_APPS ||
            pkg.startsWith("com.android.providers.") ||
            pkg.startsWith("com.google.android.permissioncontroller") ||
            pkg.startsWith("com.samsung.android.settings") ||
            pkg.startsWith("com.sec.android.app.launcher")) return false
        return AppGroupPolicy.appId(pkg) != null
    }

    private fun addInterval(totals: MutableMap<String, Long>, id: String, from: Long, to: Long) {
        val pieces = mutableMapOf<String, Long>()
        UsageAccounting.addActiveInterval(pieces, from, to, zone)
        for ((date, millis) in pieces) {
            val key = "$date|$id"
            totals[key] = (totals[key] ?: 0L) + millis
        }
    }

    private fun parseTotals(key: String): MutableMap<String, Long> {
        val raw = runCatching { JSONObject(prefs.getString(key, "{}")) }.getOrDefault(JSONObject())
        val min = LocalDate.now(zone).minusDays(35)
        // Prioritize current/recent days at the size cap; JSON key iteration is unordered.
        return raw.keys().asSequence().mapNotNull { record ->
            val date = runCatching { LocalDate.parse(record.substringBefore('|')) }.getOrNull()
                ?: return@mapNotNull null
            val ms = raw.optLong(record, -1)
            if (date < min || date > LocalDate.now(zone).plusDays(1) || ms < 0) null
            else record to ms
        }.sortedWith(compareByDescending<Pair<String, Long>> { it.first.substringBefore('|') }
            .thenBy { it.first }).take(MAX_RECORDS).toMap(mutableMapOf())
    }

    private fun checkpoint(now: Long, anchor: Long, foreground: ForegroundActivities,
                           interactive: Boolean, unlocked: Boolean,
                           apps: Map<String, Long>?, groups: Map<String, Long>?) {
        val activities = JSONArray()
        foreground.snapshot().forEach { activity ->
            activities.put(JSONObject().put("pkg", activity.packageName)
                .put("cls", activity.className.orEmpty()))
        }
        val edit = prefs.edit()
            .putLong("checkpoint", now).putLong("boot_anchor", anchor)
            .putString("foreground", foreground.packageName)
            .putString("foreground_activities", activities.toString())
            .putBoolean("interactive", interactive).putBoolean("unlocked", unlocked)
        if (apps != null && groups != null) {
            val a = JSONObject()
            val g = JSONObject()
            apps.forEach { (k, v) -> a.put(k, v) }
            groups.forEach { (k, v) -> g.put(k, v) }
            edit.putString("apps", a.toString()).putString("groups", g.toString())
        }
        check(edit.commit()) { "Failed to save app usage checkpoint" }
    }

    companion object {
        private val LOCK = Any()
        private data class Observation(val pkg: String, val at: Long)
        @Volatile private var foregroundObservation: Observation? = null

        /** Only the accessibility root package, never any screen contents. In memory only. */
        fun observeForeground(pkg: String?, at: Long = System.currentTimeMillis()) {
            foregroundObservation = pkg?.takeIf { it.isNotBlank() }?.let { Observation(it, at) }
        }

        private const val MAX_RECORDS = 3000
        private val NON_APPS = setOf(
            "com.android.settings", "com.android.systemui",
            "com.android.permissioncontroller", "com.android.launcher3",
            "com.android.phone", "com.android.dialer",
            "com.android.inputmethod.latin", "com.google.android.inputmethod.latin",
            "com.google.android.apps.nexuslauncher"
        )
        private val BROWSERS = setOf(
            "com.android.chrome", "org.mozilla.firefox", "org.mozilla.fenix",
            "com.sec.android.app.sbrowser", "com.microsoft.emmx", "com.brave.browser",
            "com.opera.browser", "com.opera.mini.native", "com.duckduckgo.mobile.android",
            "com.vivaldi.browser", "com.kiwibrowser.browser"
        )
    }
}
