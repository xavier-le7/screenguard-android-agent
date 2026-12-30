package fr.sevenskies.screenguard.enforcement

import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import fr.sevenskies.screenguard.usage.AppCollectionPolicy

/** Read-only projection. Does not grant time, modify counters or enforce restrictions. */
object QuotaDashboard {
    data class Receipt(val limitKnown: Boolean, val limitMinutes: Int?, val windowEnd: String?)
    enum class GlobalKind { UNKNOWN, BLOCKED, PASS, WINDOW, UNLIMITED, BUDGET }
    data class Global(val kind: GlobalKind, val seconds: Long?, val windowEnd: LocalTime?)

    fun global(receipt: Receipt?, policy: EnforcementPolicy.Result, now: LocalTime,
               passSeconds: Long): Global {
        val end = receipt?.windowEnd?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        if (passSeconds > 0 && policy.mode == EnforcementPolicy.Mode.ALLOW)
            return Global(GlobalKind.PASS, passSeconds, null)
        if (policy.mode == EnforcementPolicy.Mode.LOCK)
            return Global(GlobalKind.BLOCKED, policy.secondsRemaining, end)
        if (policy.mode == EnforcementPolicy.Mode.UNKNOWN)
            return Global(GlobalKind.UNKNOWN, null, null)
        if (receipt?.limitKnown == true && receipt.limitMinutes == null) {
            if (end != null)
                return Global(GlobalKind.WINDOW, Duration.between(now, end).seconds.coerceAtLeast(0), end)
            return Global(GlobalKind.UNLIMITED, null, null)
        }
        // Finite limit, or older server metadata missing: the effective remaining
        // is the server's entitlement (possibly capped by the current window).
        return Global(GlobalKind.BUDGET, policy.secondsRemaining, end)
    }

    enum class Quality { CURRENT, ESTIMATE, UNKNOWN }
    data class GroupRow(val id: String, val name: String, val budgetSeconds: Long,
                        val remainingSeconds: Long?, val quality: Quality,
                        val builtin: String? = null)

    fun groups(config: AppGroupPolicy.Config?, today: LocalDate, nowMillis: Long,
               local: Map<String, Long>?, localCheckpointMillis: Long,
               elsewhere: Map<String, Long>?, serverReceiptMillis: Long): List<GroupRow> {
        val quality = when {
            local == null || elsewhere == null -> Quality.UNKNOWN
            !AppCollectionPolicy.fresh(nowMillis, localCheckpointMillis) ||
                !AppCollectionPolicy.fresh(nowMillis, serverReceiptMillis, 90_000L) -> Quality.ESTIMATE
            else -> Quality.CURRENT
        }
        return config?.groups.orEmpty().mapNotNull { group ->
            // The permanent deny bucket is not a time allowance. Keep ordinary
            // zero-minute groups visible (e.g. Games blocked for this weekday).
            if (group.builtin == "blocked") return@mapNotNull null
            val budget = AppGroupPolicy.budgetSeconds(group, today) ?: return@mapNotNull null
            val remaining = if (budget == 0L) 0L else if (local != null && elsewhere != null)
                AppGroupPolicy.remainingForGroup(group, local, elsewhere, today) else null
            GroupRow(group.id, group.name, budget, remaining, quality, group.builtin)
        }
    }
}
