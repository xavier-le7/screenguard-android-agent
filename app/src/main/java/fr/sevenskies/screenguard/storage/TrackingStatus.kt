package fr.sevenskies.screenguard.storage

import android.content.Context
import fr.sevenskies.screenguard.enforcement.EnforcementPolicy
import fr.sevenskies.screenguard.enforcement.ParentLockPolicy
import fr.sevenskies.screenguard.protocol.ScreenGuardProtocol
import java.time.LocalDate
import java.time.LocalTime

/**
 * Persistent policy receipt, shared by the network foreground service,
 * accessibility UI, and the parent diagnostic screen.
 * Updates that form one receipt are committed atomically.
 */
class TrackingStatus(context: Context) {
    private val prefs = context.getSharedPreferences("screen_guard_status", Context.MODE_PRIVATE)
    private val appPolicies = AppPolicyStore(context)
    private val ledger = fr.sevenskies.screenguard.usage.UsageLedger(context)

    fun passRemainingSeconds(): Long = ledger.passRemainingSeconds()

    fun currentTimeRequest(): ScreenGuardProtocol.TimeRequestState? {
        if (prefs.getString("time_request_date", null) != LocalDate.now().toString()) return null
        val id = prefs.getString("time_request_id", null) ?: return null
        return ScreenGuardProtocol.TimeRequestState(id,
            prefs.getInt("time_request_minutes", 0), prefs.getString("time_request_status", "") ?: "",
            prefs.getString("time_request_group", null), prefs.getString("time_request_answer", null),
            prefs.getInt("time_request_granted", -1).takeIf { it > 0 })
    }

    fun parentLockActive(nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): Boolean =
        appPolicies.parentLock()?.isActive(nowEpochSeconds) == true

    var trackingEnabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    /** Local 60-second parent diagnostics; never sent to the server. */
    var testLockUntilMillis: Long
        get() = prefs.getLong("test_lock_until", 0L)
        set(value) { prefs.edit().putLong("test_lock_until", value).commit() }

    var accessibilityServiceConnected: Boolean
        get() = prefs.getBoolean("accessibility_service_connected", false)
        set(value) { prefs.edit().putBoolean("accessibility_service_connected", value).apply() }

    var lastGuardPackage: String
        get() = prefs.getString("last_guard_package", "aucune") ?: "aucune"
        set(value) { prefs.edit().putString("last_guard_package", value).apply() }

    var lastGuardReason: String
        get() = prefs.getString("last_guard_reason", "Aucune évaluation") ?: "Aucune évaluation"
        set(value) { prefs.edit().putString("last_guard_reason", value).apply() }

    var lastGuardEvaluatedAt: Long
        get() = prefs.getLong("last_guard_evaluated_at", 0L)
        set(value) { prefs.edit().putLong("last_guard_evaluated_at", value).apply() }

    /** Opt-in: overlay only on settings that could disable child protection. */
    var settingsGuardEnabled: Boolean
        get() = prefs.getBoolean("settings_guard_enabled", false)
        set(value) { prefs.edit().putBoolean("settings_guard_enabled", value).commit() }

    /** Diagnostic only. Does not store Settings screen content or user-entered data. */
    var lastSettingsGuardDiagnostic: String
        get() = prefs.getString("settings_diagnostic", "Aucune page vérifiée") ?: "Aucune page vérifiée"
        set(value) { prefs.edit().putString("settings_diagnostic", value).apply() }

    var lastSettingsGuardCheckedAt: Long
        get() = prefs.getLong("settings_diagnostic_at", 0L)
        set(value) { prefs.edit().putLong("settings_diagnostic_at", value).apply() }

    /** Short parent-authorized window to reach restricted system settings. */
    var settingsAuthorizedUntilMillis: Long
        get() = prefs.getLong("settings_authorized_until", 0L)
        set(value) { prefs.edit().putLong("settings_authorized_until", value).commit() }

    var restrictionsEnabled: Boolean
        get() = prefs.getBoolean("restrictions_enabled", false)
        set(value) { prefs.edit().putBoolean("restrictions_enabled", value).commit() }

    var serviceRunning: Boolean
        get() = prefs.getBoolean("running", false)
        set(value) { prefs.edit().putBoolean("running", value).apply() }

    var message: String
        get() = prefs.getString("message", "Non démarré") ?: "Non démarré"
        set(value) { prefs.edit().putString("message", value).apply() }

    var remainingMinutes: Int
        get() = prefs.getInt("remaining", -1)
        set(value) { prefs.edit().putInt("remaining", value).apply() }

    var enforce: String
        get() = prefs.getString("enforce", "?") ?: "?"
        set(value) { prefs.edit().putString("enforce", value).apply() }

    var lastHealthAlertMillis: Long
        get() = prefs.getLong("last_health_alert", 0L)
        set(value) { prefs.edit().putLong("last_health_alert", value).apply() }

    var lastHealthIssue: String
        get() = prefs.getString("last_health_issue", "") ?: ""
        set(value) { prefs.edit().putString("last_health_issue", value).apply() }

    var lastFallbackCollectionMillis: Long
        get() = prefs.getLong("last_fallback", 0L)
        set(value) { prefs.edit().putLong("last_fallback", value).apply() }

    var lastCollectionMillis: Long
        get() = prefs.getLong("last_sample", 0L)
        set(value) { prefs.edit().putLong("last_sample", value).apply() }

    var lastServerUpdateMillis: Long
        get() = prefs.getLong("updated_at", 0L)
        set(value) { prefs.edit().putLong("updated_at", value).apply() }

    var lastWarnedThreshold: Int
        get() = prefs.getInt("warned_threshold", Int.MAX_VALUE)
        set(value) { prefs.edit().putInt("warned_threshold", value).apply() }

    /** Display metadata only: enforcement continues using the existing receipt. */
    fun dashboardReceipt(today: LocalDate): fr.sevenskies.screenguard.enforcement.QuotaDashboard.Receipt? {
        val fields = prefs.all
        if (fields["quota_date"] != today.toString()) return null
        return fr.sevenskies.screenguard.enforcement.QuotaDashboard.Receipt(
            fields["dashboard_limit_known"] == true &&
                fields["receipt_had_pass"] != true && fields["server_parent_lock_receipt"] != true,
            (fields["dashboard_limit_minutes"] as? Int)?.takeIf { it >= 0 },
            fields["window_end"] as? String
        )
    }

    fun updateFromServer(
        decision: ScreenGuardProtocol.RemainingDecision,
        localUsedSeconds: Long
    ) {
        val newDay = LocalDate.now().toString()
        val changed = newDay != prefs.getString("quota_date", null)
        // The server's displayed remaining includes the pass plus ordinary time.
        // Store only its ordinary portion, and project the pass separately from
        // actual local usage. If the pass expires offline, ordinary rules return.
        val pass = decision.passRemainingSeconds ?: 0L
        val ordinaryMinutes = if (decision.minutes < 0) decision.minutes
            else (decision.minutes - ((pass + 59L) / 60L).toInt()).coerceAtLeast(0)
        val previouslyAllowed = prefs.getInt("remaining", -1)
        val bonusGranted = !changed && previouslyAllowed >= 0 &&
            ordinaryMinutes > previouslyAllowed + 1
        check(prefs.edit()
            .putString("quota_date", newDay)
            .putInt("remaining", ordinaryMinutes)
            .putString("enforce", decision.enforce)
            .putBoolean("receipt_had_pass", pass > 0)
            .putString("time_request_date", newDay)
            .putString("time_request_id", decision.timeRequest?.id)
            .putInt("time_request_minutes", decision.timeRequest?.minutes ?: 0)
            .putString("time_request_status", decision.timeRequest?.status)
            .putString("time_request_group", decision.timeRequest?.groupId)
            .putString("time_request_answer", decision.timeRequest?.answer)
            .putInt("time_request_granted", decision.timeRequest?.grantedMinutes ?: -1)
            // Server 0.10.22 sends lock with the REAL remaining quota for parent locks.
            .putBoolean("server_parent_lock_receipt",
                decision.enforce == "lock" && decision.minutes > 0 && parentLockActive())
            .putLong("local_usage_at_receipt", localUsedSeconds)
            .putString("window_end", decision.currentWindowEndsAt)
            .putBoolean("dashboard_limit_known", decision.limitTodayKnown)
            .putInt("dashboard_limit_minutes", decision.limitTodayMinutes ?: -1)
            .putLong("updated_at", System.currentTimeMillis())
            .apply {
                if (changed || bonusGranted) putInt("warned_threshold", Int.MAX_VALUE)
            }
            .commit())
    }

    fun warningThresholds(): List<Int> =
        prefs.getString("warning_thresholds", null)
            ?.split(',')?.mapNotNull { it.toIntOrNull() } ?: listOf(15, 5, 1)

    fun setWarningThresholds(values: List<Int>) {
        val list = values.filter { it > 0 }.distinct().sortedDescending()
        check(prefs.edit().putString("warning_thresholds", list.joinToString(",")).commit())
    }

    fun policyAt(todayUsed: Long, nowDate: LocalDate = LocalDate.now(),
                 nowTime: LocalTime = LocalTime.now(),
                 nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): EnforcementPolicy.Result {
        val pass = passRemainingSeconds()
        if (pass > 0 && prefs.getString("quota_date", null) == nowDate.toString()) {
            return EnforcementPolicy.Result(EnforcementPolicy.Mode.ALLOW, pass, "Laissez-passer parental")
        }
        if (parentLockActive(nowEpochSeconds)) {
            return EnforcementPolicy.Result(
                EnforcementPolicy.Mode.LOCK, null, "Verrouillé par un parent")
        }
        // A server lock receipt obtained during a parent lock must not survive
        // its expiry or explicit removal. Keep real quota, not a fabricated zero.
        val expiredOrClearedParentLock =
            prefs.getBoolean("server_parent_lock_receipt", false) &&
            enforce == "lock" && remainingMinutes > 0
        // A pass has no window_end in the server receipt. When it ends, fall
        // back to the cached weekly/extended schedule rather than granting time
        // outside allowed hours.
        if ((expiredOrClearedParentLock || prefs.getBoolean("receipt_had_pass", false)) &&
            !appPolicies.scheduleAllows(nowDate, nowTime)) {
            return EnforcementPolicy.Result(
                EnforcementPolicy.Mode.LOCK, 0, "Hors plage horaire autorisée")
        }
        val projectedEnforce = ParentLockPolicy.projectEnforcement(
            enforce, remainingMinutes, expiredOrClearedParentLock)

        val thresholds = prefs.getString("warning_thresholds", null)
            ?.split(',')?.mapNotNull { it.toIntOrNull() }
            ?: listOf(15, 5, 1)
        val day = prefs.getString("quota_date", null)?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
        }
        return EnforcementPolicy.evaluate(
            EnforcementPolicy.Snapshot(
                date = day,
                remainingMinutes = remainingMinutes,
                enforce = projectedEnforce,
                localUsedSecondsAtReceipt = prefs.getLong("local_usage_at_receipt", 0L),
                currentWindowEndsAt = prefs.getString("window_end", null),
                thresholds = thresholds
            ), nowDate, nowTime, ledger.countedTodaySeconds()
        )
    }
}
