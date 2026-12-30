package fr.sevenskies.screenguard.enforcement

import fr.sevenskies.screenguard.enforcement.EnforcementPolicy.Mode
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ForegroundBlockPolicyTest {
    @Test fun staleUsageDoesNotClearKnownGlobalLock() {
        assertTrue(ForegroundBlockPolicy.collectionAllowsEvaluation(false, Mode.LOCK))
        for (mode in listOf(Mode.UNKNOWN, Mode.ALLOW, Mode.WARN)) {
            assertFalse(ForegroundBlockPolicy.collectionAllowsEvaluation(false, mode))
        }
        for (mode in Mode.values()) {
            assertTrue(ForegroundBlockPolicy.collectionAllowsEvaluation(true, mode))
        }
    }

    @Test fun previousDaysQuotaDoesNotBecomeAStaleLock() {
        val today = LocalDate.of(2026, 12, 29)
        val snapshot = EnforcementPolicy.Snapshot(today.minusDays(1), 0, "lock", 0, null, emptyList())
        val result = EnforcementPolicy.evaluate(snapshot, today, LocalTime.NOON, 0)
        assertEquals(Mode.UNKNOWN, result.mode)
        assertFalse(ForegroundBlockPolicy.collectionAllowsEvaluation(false, result.mode))
    }

    @Test fun globalQuotaAlsoBlocksAppsWithoutSpecificLimits() {
        assertTrue(ForegroundBlockPolicy.shouldBlock(false, Mode.LOCK, false, false))
        assertTrue(ForegroundBlockPolicy.shouldBlock(false, Mode.LOCK, false, true))
        assertFalse(ForegroundBlockPolicy.shouldBlock(false, Mode.ALLOW, false, false))
        assertTrue(ForegroundBlockPolicy.shouldBlock(false, Mode.ALLOW, false, true))
        assertTrue(ForegroundBlockPolicy.shouldBlock(false, Mode.WARN, false, true))
        assertTrue(ForegroundBlockPolicy.shouldBlock(false, Mode.ALLOW, true, false))
    }

    @Test fun essentialAppsRemainReachableEvenUnderEveryBlock() {
        for (mode in Mode.values()) {
            assertFalse(ForegroundBlockPolicy.shouldBlock(true, mode, true, true))
        }
    }
}
