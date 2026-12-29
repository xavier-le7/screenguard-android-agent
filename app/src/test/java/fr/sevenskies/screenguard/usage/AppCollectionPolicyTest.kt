package fr.sevenskies.screenguard.usage

import org.junit.Assert.*
import org.junit.Test

class AppCollectionPolicyTest {
    private val day = 1_800_000_000_000L
    private val boot = day - 500_000L
    private val checkpoint = day + 60_000L

    @Test fun normalSamplesStartAtTheCommittedCheckpoint() {
        val p = AppCollectionPolicy.replay(day + 70_000, checkpoint, boot, boot, day)
        assertEquals(checkpoint, p.from)
        assertTrue(p.restoreActivities)
    }

    @Test fun rebootDoesNotReplayAlreadyCommittedTimeOrAssumeAppWasOpen() {
        val nextBoot = day + 120_000
        val p = AppCollectionPolicy.replay(day + 125_000, checkpoint, nextBoot, boot, day)
        assertEquals(nextBoot, p.from)
        assertFalse(p.restoreActivities)
    }

    @Test fun backwardClockRebasesWithoutReplayingExistingTotals() {
        val now = day + 55_000
        val p = AppCollectionPolicy.replay(now, checkpoint, boot - 5_000, boot, day)
        assertEquals(now, p.from)
        assertFalse(p.restoreActivities)
    }

    @Test fun firstUseReplaysTodayButLongGapNeverReplaysBeforeCheckpoint() {
        val first = AppCollectionPolicy.replay(day + 100_000, 0, boot, 0, day)
        assertEquals(day, first.from)
        assertTrue(first.inferInitialState)
        val laterDay = day + 4L * 24 * 3600 * 1000
        val gap = AppCollectionPolicy.replay(laterDay + 10_000, checkpoint, boot, boot, laterDay)
        assertEquals(laterDay, gap.from)
        assertFalse(gap.restoreActivities)
    }

    @Test fun appFallbackIsIndependentOfHealthyScreenService() {
        val now = day + 100_000
        assertTrue(AppCollectionPolicy.fresh(now, now - 1_000))
        assertTrue(AppCollectionPolicy.fallbackNeeded(true, now, now - 30_000))
        assertFalse(AppCollectionPolicy.fallbackNeeded(true, now, now - 1_000))
        assertTrue(AppCollectionPolicy.fallbackNeeded(false, now, now - 1_000))
        assertFalse(AppCollectionPolicy.fresh(now, 0))
        assertFalse(AppCollectionPolicy.fresh(now, now + 1_000))
        assertFalse(AppCollectionPolicy.fresh(now, now - 121_000))
    }
}
