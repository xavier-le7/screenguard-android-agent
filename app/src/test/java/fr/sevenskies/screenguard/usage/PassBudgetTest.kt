package fr.sevenskies.screenguard.usage

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class PassBudgetTest {
    private val date = LocalDate.of(2026, 12, 23)
    private val zone = ZoneId.of("Europe/Paris")
    private val midnight = date.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun repeatedReceiptCannotReplenishUnreportedUse() {
        val first = PassBudget.receipt(null, date, 60)
        val debit = PassBudget.debit(first, midnight + 1000, midnight + 31000, zone)
        assertEquals(30_000L, debit.state.remainingMillis)
        assertEquals(30_000L, PassBudget.receipt(debit.state, date, 60).remainingMillis)
        assertEquals(30_000L, PassBudget.receipt(debit.state, date, 30).remainingMillis)
        val ended = PassBudget.debit(debit.state, midnight + 31_000, midnight + 61_000, zone).state
        assertEquals(0L, PassBudget.receipt(ended, date, 60).remainingMillis)
    }

    @Test fun explicitNewGrantIncreaseRevocationAndMidnight() {
        var state = PassBudget.receipt(null, date, 20)
        state = PassBudget.debit(state, midnight, midnight + 10_000, zone).state
        assertEquals(40_000L, PassBudget.receipt(state, date, 50).remainingMillis)
        assertEquals(0L, PassBudget.receipt(state, date, null).remainingMillis)
        assertFalse(PassBudget.active(state, date.plusDays(1)))
        val boundary = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val debit = PassBudget.debit(state, boundary - 5_000, boundary + 20_000, zone)
        assertEquals(BlockedInterval(boundary - 5_000, boundary), debit.interval)
        assertEquals(5_000L, debit.state.remainingMillis)
        assertFalse(PassBudget.active(debit.state, date.plusDays(1)))
    }

    @Test fun passExpiresPartwayThroughAnActiveInterval() {
        val state = PassBudget.receipt(null, date, 10)
        val debit = PassBudget.debit(state, midnight + 1000, midnight + 21_000, zone)
        assertEquals(BlockedInterval(midnight + 1000, midnight + 11_000), debit.interval)
        assertEquals(0L, debit.state.remainingMillis)
        var groupMs = 0L
        UsageExclusions.forEachAllowed(midnight + 1000, midnight + 21_000, listOf(debit.interval!!)) { a,b ->
            groupMs += b - a
        }
        assertEquals(10_000L, groupMs)
    }
}
