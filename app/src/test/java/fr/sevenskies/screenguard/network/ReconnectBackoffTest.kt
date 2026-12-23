package fr.sevenskies.screenguard.network

import org.junit.Assert.*
import org.junit.Test

class ReconnectBackoffTest {
    @Test fun rapidAcceptedThenRejectedSessionsNeverResetBackoff() {
        var index = 0
        val delays = mutableListOf<Long>()
        repeat(8) {
            val decision = ReconnectBackoff.afterDisconnect(index, 150L)
            delays.add(decision.delaySeconds)
            index = decision.nextIndex
        }
        assertEquals(listOf(5L, 10L, 30L, 60L, 120L, 300L, 300L, 300L), delays)
    }

    @Test fun stableConnectionResetsBackoffOnlyAtSixtySeconds() {
        val short = ReconnectBackoff.afterDisconnect(4, 59_999)
        assertEquals(120L, short.delaySeconds)
        assertEquals(5, short.nextIndex)
        val stable = ReconnectBackoff.afterDisconnect(5, 60_000)
        assertEquals(5L, stable.delaySeconds)
        assertEquals(1, stable.nextIndex)
    }

    @Test fun handshakeFailureWithoutSessionAdvancesPenalty() {
        assertEquals(30L, ReconnectBackoff.afterDisconnect(2, 0).delaySeconds)
        assertEquals(5L, ReconnectBackoff.afterDisconnect(-10, -1).delaySeconds)
    }

    @Test fun screenUnlockCannotBypassPendingRetryButNetworkRecoveryCan() {
        assertFalse(ReconnectBackoff.mayRefresh(11_000L, 60_000L, false))
        assertTrue(ReconnectBackoff.mayRefresh(60_000L, 60_000L, false))
        assertTrue(ReconnectBackoff.mayRefresh(11_000L, 60_000L, true))
    }
    @Test fun unreachableServerRetriesAtLeastEveryThirtySeconds() {
        var index = 0
        val delays = mutableListOf<Long>()
        repeat(8) {
            val decision = ReconnectBackoff.afterDisconnect(index, 0, connectFailed = true)
            delays.add(decision.delaySeconds)
            index = decision.nextIndex
        }
        assertEquals(listOf(5L, 10L, 30L, 30L, 30L, 30L, 30L, 30L), delays)
        assertEquals(300L, ReconnectBackoff.afterDisconnect(index, 20L).delaySeconds)
    }

}
