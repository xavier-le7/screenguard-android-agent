package fr.sevenskies.screenguard.usage

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.os.PowerManager
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Device-local, crash-safe usage ledger. We measure unlocked interactive time
 * (not simply a process running). UsageEvents backfills gaps after a service
 * restart, as long as the system still retains those events. No Accessibility
 * and no Device Owner required.
 *
 * Android may withhold events while the device is locked; in this case the
 * checkpoint remains unchanged and processing resumes on the next unlocked
 * sample. No usage is reported until PACKAGE_USAGE_STATS is granted.
 */
class UsageLedger(private val context: Context) {
    private val prefs = context.getSharedPreferences("screen_guard_usage", Context.MODE_PRIVATE)
    private val usageStats = context.getSystemService(UsageStatsManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)
    private val zone get() = ZoneId.systemDefault()

    fun hasPermission(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        ) == AppOpsManager.MODE_ALLOWED
    }

    fun collect(): Boolean = synchronized(LEDGER_LOCK) {
        if (!hasPermission() || !userManager.isUserUnlocked) return@synchronized false
        val now = System.currentTimeMillis()
        val currentAnchor = now - SystemClock.elapsedRealtime()
        val currentInteractive = power.isInteractive
        val currentUnlocked = !keyguard.isKeyguardLocked
        val previous = prefs.getLong("checkpoint", 0L)
        val priorAnchor = prefs.getLong("boot_anchor", 0L)
        if (previous == 0L || now <= previous || now - previous > MAX_REPLAY_MILLIS ||
            priorAnchor == 0L || abs(currentAnchor - priorAnchor) > MAX_BOOT_DRIFT_MILLIS) {
            persistCheckpoint(now, currentAnchor, currentInteractive, currentUnlocked, null)
            return@synchronized true
        }

        // Returns null when Android does not yet expose the usage history.
        val events = usageStats.queryEvents(previous, now) ?: return@synchronized false
        val totals = readTotals()
        val passTotals = readPassTotals()
        var pass = readPass()
        val intervals = readPassIntervals(now).toMutableList()
        fun credit(from: Long, to: Long) {
            UsageAccounting.addActiveInterval(totals, from, to, zone)
            pass?.let { budget ->
                val debit = PassBudget.debit(budget, from, to, zone)
                pass = debit.state
                debit.interval?.let { interval ->
                    UsageAccounting.addActiveInterval(passTotals, interval.start, interval.end, zone)
                    // Adjacent samples form a single interval. Keep enough history
                    // for AppUsageLedger's three-day replay across service restarts.
                    val last = intervals.lastOrNull()
                    if (last != null && last.end == interval.start) {
                        intervals[intervals.lastIndex] = BlockedInterval(last.start, interval.end)
                    } else intervals.add(interval)
                }
            }
        }
        val blocked = OverlayUsageGate.snapshot(context, now)
        var cursor = previous
        var interactive = prefs.getBoolean("interactive", false)
        var unlocked = prefs.getBoolean("unlocked", false)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val at = event.timeStamp.coerceIn(cursor, now)
            if (interactive && unlocked) {
                UsageExclusions.forEachAllowed(cursor, at, blocked) { from, to ->
                    credit(from, to)
                }
            }
            cursor = at
            when (event.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> interactive = true
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> interactive = false
                UsageEvents.Event.KEYGUARD_HIDDEN -> unlocked = true
                UsageEvents.Event.KEYGUARD_SHOWN -> unlocked = false
            }
        }
        if (interactive && unlocked) {
            UsageExclusions.forEachAllowed(cursor, now, blocked) { from, to ->
                credit(from, to)
            }
        }
        // Hardware is authoritative for the NEXT interval if vendor event
        // reporting is incomplete; never rewrite historical time retroactively.
        persistCheckpoint(now, currentAnchor, currentInteractive, currentUnlocked, totals,
            pass, passTotals, intervals)
        true
    }

    fun usageSnapshot(): Map<String, Long> = synchronized(LEDGER_LOCK) {
        readTotals().mapValues { (_, millis) -> millis / 1000L }
            .filterValues { it > 0L }
    }

    fun todaySeconds(): Long = synchronized(LEDGER_LOCK) {
        readTotals()[LocalDate.now(zone).toString()]?.div(1000L) ?: 0L
    }

    /** The total and pass snapshots are read atomically under the same ledger lock. */
    data class WireUsage(val total: Map<String, Long>, val pass: Map<String, Long>)
    fun wireUsage(): WireUsage = synchronized(LEDGER_LOCK) {
        val total = readTotals().mapValues { it.value / 1000L }.filterValues { it > 0L }
        val pass = readPassTotals().mapValues { (day, ms) ->
            (ms / 1000L).coerceAtMost(total[day] ?: 0L)
        }.filterValues { it > 0L }
        WireUsage(total, pass)
    }

    fun countedTodaySeconds(): Long = synchronized(LEDGER_LOCK) {
        val date = LocalDate.now(zone).toString()
        ((readTotals()[date] ?: 0) - (readPassTotals()[date] ?: 0)).coerceAtLeast(0) / 1000L
    }

    fun passRemainingSeconds(): Long = synchronized(LEDGER_LOCK) {
        val state = readPass()
        if (!PassBudget.active(state, LocalDate.now(zone))) 0L
        else (state!!.remainingMillis + 999L) / 1000L
    }

    /** Called with an authenticated remaining_update; settle previous time first. */
    fun receivePass(seconds: Long?) = synchronized(LEDGER_LOCK) {
        // If stats cannot be collected, fail closed for newly granted time.
        val ready = runCatching { collect() }.getOrDefault(false)
        val day = LocalDate.now(zone)
        val next = PassBudget.receipt(readPass(), day, if (ready) seconds else null)
        check(prefs.edit().putString("pass_date", day.toString())
            .putLong("pass_reported_ms", next.reportedMillis)
            .putLong("pass_remaining_ms", next.remainingMillis).commit())
    }

    fun lastCheckpointMillis(): Long = synchronized(LEDGER_LOCK) {
        prefs.getLong("checkpoint", 0L)
    }

    /** Atomically expose the pass intervals and their settled upper boundary. */
    data class AppAccountingBoundary(
        val checkpoint: Long, val passIntervals: List<BlockedInterval>, val passActive: Boolean
    )
    fun appAccountingBoundary(): AppAccountingBoundary = synchronized(LEDGER_LOCK) {
        AppAccountingBoundary(prefs.getLong("checkpoint", 0L),
            readPassIntervals(System.currentTimeMillis()),
            PassBudget.active(readPass(), LocalDate.now(zone)))
    }

    fun passIntervals(): List<BlockedInterval> = synchronized(LEDGER_LOCK) {
        readPassIntervals(System.currentTimeMillis())
    }

    private fun readPass(): PassBudget.State? {
        val date = prefs.getString("pass_date", null)?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
        } ?: return null
        return PassBudget.State(date, prefs.getLong("pass_reported_ms", 0).coerceAtLeast(0),
            prefs.getLong("pass_remaining_ms", 0).coerceAtLeast(0))
    }

    private fun readPassTotals(): MutableMap<String, Long> {
        val json = runCatching { JSONObject(prefs.getString("pass_days", "{}")) }.getOrDefault(JSONObject())
        val min = LocalDate.now(zone).minusDays(30)
        return json.keys().asSequence().filter {
            runCatching { LocalDate.parse(it) >= min }.getOrDefault(false)
        }.associateWith { json.optLong(it, 0).coerceAtLeast(0) }.toMutableMap()
    }

    private fun readPassIntervals(now: Long): List<BlockedInterval> {
        val array = runCatching { org.json.JSONArray(prefs.getString("pass_intervals", "[]")) }
            .getOrDefault(org.json.JSONArray())
        val min = now - 4L * 24 * 3600 * 1000
        return (0 until array.length()).mapNotNull { i ->
            val x = array.optJSONArray(i) ?: return@mapNotNull null
            val start = x.optLong(0); val end = x.optLong(1)
            if (end > min && end > start) BlockedInterval(start, end) else null
        }
    }

    private fun readTotals(): MutableMap<String, Long> {
        val json = runCatching { JSONObject(prefs.getString("days", "{}")) }
            .getOrDefault(JSONObject())
        val totals = mutableMapOf<String, Long>()
        for (key in json.keys()) {
            val date = runCatching { LocalDate.parse(key) }.getOrNull() ?: continue
            if (date.isBefore(LocalDate.now(zone).minusDays(30))) continue
            totals[key] = json.optLong(key, 0L).coerceAtLeast(0L)
        }
        return totals
    }

    private fun persistCheckpoint(
        now: Long,
        anchor: Long,
        interactive: Boolean,
        unlocked: Boolean,
        totals: Map<String, Long>?,
        pass: PassBudget.State? = null,
        passTotals: Map<String, Long>? = null,
        intervals: List<BlockedInterval>? = null
    ) {
        val editor = prefs.edit()
            .putLong("checkpoint", now)
            .putLong("boot_anchor", anchor)
            .putBoolean("interactive", interactive)
            .putBoolean("unlocked", unlocked)
        if (totals != null) {
            val json = JSONObject()
            for ((date, millis) in totals) json.put(date, millis)
            editor.putString("days", json.toString())
        }
        if (pass != null) editor.putString("pass_date", pass.date.toString())
            .putLong("pass_reported_ms", pass.reportedMillis)
            .putLong("pass_remaining_ms", pass.remainingMillis)
        if (passTotals != null) {
            val json = JSONObject()
            for ((day, ms) in passTotals) json.put(day, ms)
            editor.putString("pass_days", json.toString())
        }
        if (intervals != null) {
            val array = org.json.JSONArray()
            for (interval in intervals) array.put(org.json.JSONArray().put(interval.start).put(interval.end))
            editor.putString("pass_intervals", array.toString())
        }
        check(editor.commit()) { "Unable to persist screen-time checkpoint" }
    }

    companion object {
        // Both foreground and accessibility services run in the same default
        // app process. A shared lock prevents overlapping read-modify-write
        // of the same persisted daily totals and usage checkpoint.
        private val LEDGER_LOCK = Any()
        private const val MAX_REPLAY_MILLIS = 3L * 24 * 60 * 60 * 1000
        private const val MAX_BOOT_DRIFT_MILLIS = 2L * 60 * 1000
    }
}
