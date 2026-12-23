package fr.sevenskies.screenguard.usage

import java.time.LocalDate
import java.time.ZoneId

/**
 * Parent-authorized usage-time budget, received only from authenticated
 * remaining_update. A repeated/stale report cannot replenish locally used time.
 */
object PassBudget {
    data class State(val date: LocalDate, val reportedMillis: Long, val remainingMillis: Long)
    data class Debit(val state: State, val interval: BlockedInterval?)

    fun receipt(previous: State?, date: LocalDate, seconds: Long?): State {
        val reported = (seconds ?: 0L).coerceIn(0L, 86_400L) * 1000L
        if (previous == null || previous.date != date)
            return State(date, reported, reported)
        val increase = (reported - previous.reportedMillis).coerceAtLeast(0)
        return State(date, reported, minOf(reported, previous.remainingMillis + increase))
    }

    /** Consume actual unlocked interactive time only; never carry a pass past midnight. */
    fun debit(state: State, from: Long, to: Long, zone: ZoneId): Debit {
        if (state.remainingMillis <= 0L || to <= from) return Debit(state, null)
        val start = state.date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = state.date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val first = maxOf(start, from)
        val last = minOf(end, to, first + state.remainingMillis)
        if (last <= first) return Debit(state, null)
        return Debit(state.copy(remainingMillis = state.remainingMillis - (last - first)),
            BlockedInterval(first, last))
    }

    fun active(state: State?, day: LocalDate): Boolean =
        state != null && state.date == day && state.remainingMillis > 0
}
