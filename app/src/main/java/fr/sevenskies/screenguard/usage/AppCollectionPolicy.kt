package fr.sevenskies.screenguard.usage

import kotlin.math.abs

/**
 * Select a non-overlapping replay window. Never discard an already committed
 * daily cumulative total or replay before its checkpoint.
 */
object AppCollectionPolicy {
    const val SAMPLE_STALE_MILLIS = 25_000L
    const val ENFORCEMENT_STALE_MILLIS = 120_000L
    private const val MAX_REPLAY = 3L * 24 * 3600 * 1000
    private const val MAX_BOOT_DRIFT = 120_000L

    data class Replay(val from: Long, val restoreActivities: Boolean, val inferInitialState: Boolean)

    fun replay(now: Long, old: Long, anchor: Long, priorAnchor: Long, dayStart: Long): Replay {
        if (old <= 0L) return Replay(minOf(dayStart, now), false, true)
        // Wall clock went backwards: rebase without replaying old snapshots.
        if (now <= old) return Replay(now, false, false)
        if (priorAnchor == 0L || abs(priorAnchor - anchor) > MAX_BOOT_DRIFT) {
            // A new boot may have an event history starting only at boot. Never
            // assume an active app across shutdown or a wall-clock discontinuity.
            val start = if (anchor > old && anchor <= now) anchor else now
            return Replay(start, false, true)
        }
        if (now - old > MAX_REPLAY)
            return Replay(minOf(now, maxOf(old, dayStart)), false, true)
        return Replay(old, true, false)
    }

    fun fresh(now: Long, checkpoint: Long, maxAge: Long = ENFORCEMENT_STALE_MILLIS): Boolean =
        checkpoint > 0L && now - checkpoint in 0L..maxAge

    fun fallbackNeeded(running: Boolean, now: Long, checkpoint: Long): Boolean =
        !running || !fresh(now, checkpoint, SAMPLE_STALE_MILLIS)
}
