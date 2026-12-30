package fr.sevenskies.screenguard.enforcement

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class QuotaDashboardTest {
    private val today = LocalDate.of(2026, 12, 29) // Tuesday
    private val now = LocalTime.of(19, 45)
    private val epoch = 900_000L
    private val allowed = EnforcementPolicy.Result(EnforcementPolicy.Mode.ALLOW, 9900L, "allow")
    private fun group(id: String, minutes: Int?, adjustment: Int = 0) =
        AppGroupPolicy.Group(id, id, emptyList(), minutes?.let { mapOf(1 to it) }.orEmpty(), adjustment)
    private fun cfg(vararg groups: AppGroupPolicy.Group) =
        AppGroupPolicy.Config(groups.toList(), null, emptySet())

    @Test fun noDailyLimitAndActiveWindowUsesWallClockCountdown() {
        val receipt = QuotaDashboard.Receipt(true, null, "22:30:00")
        assertEquals(QuotaDashboard.GlobalKind.WINDOW, QuotaDashboard.global(receipt, allowed, now, 0).kind)
        assertEquals(9900L, QuotaDashboard.global(receipt, allowed, now, 0).seconds)
        assertEquals(9840L, QuotaDashboard.global(receipt, allowed, now.plusMinutes(1), 0).seconds)
    }
    @Test fun unlimitedOnlyWhenExplicitlyKnown() {
        val unlimited = QuotaDashboard.global(QuotaDashboard.Receipt(true, null, null), allowed, now, 0)
        assertEquals(QuotaDashboard.GlobalKind.UNLIMITED, unlimited.kind)
        assertEquals(QuotaDashboard.GlobalKind.BUDGET,
            QuotaDashboard.global(QuotaDashboard.Receipt(false, null, null), allowed, now, 0).kind)
    }
    @Test fun finiteLimitRetainsEffectiveRemainingAndWindow() {
        val global = QuotaDashboard.global(QuotaDashboard.Receipt(true, 60, "22:30:00"),
            allowed.copy(secondsRemaining = 1200), now, 0)
        assertEquals(QuotaDashboard.GlobalKind.BUDGET, global.kind)
        assertEquals(1200L, global.seconds)
        assertEquals(LocalTime.of(22, 30), global.windowEnd)
    }
    @Test fun globalLockPassAndUnknownTakePriority() {
        val receipt = QuotaDashboard.Receipt(true, null, "22:30:00")
        assertEquals(QuotaDashboard.GlobalKind.BLOCKED, QuotaDashboard.global(receipt,
            allowed.copy(mode = EnforcementPolicy.Mode.LOCK, secondsRemaining = 0), now, 0).kind)
        assertEquals(QuotaDashboard.GlobalKind.PASS, QuotaDashboard.global(receipt, allowed, now, 120).kind)
        assertEquals(QuotaDashboard.GlobalKind.UNKNOWN, QuotaDashboard.global(receipt,
            allowed.copy(mode = EnforcementPolicy.Mode.UNKNOWN), now, 0).kind)
    }
    @Test fun onlyTodaysLimitedGroupsAndSharedUsage() {
        val config = cfg(group("Games", 90), group("School", null), group("zero", 0, 60),
            group("Other", 30, 10), group("Tomorrow", null).copy(dailyLimits = mapOf(2 to 60)))
        val rows = QuotaDashboard.groups(config, today, epoch, mapOf("Games" to 1200L),
            epoch, mapOf("Games" to 2700L), epoch)
        assertEquals(listOf("Games", "zero", "Other"), rows.map { it.id })
        assertEquals(listOf(1500L, 0L, 2400L), rows.map { it.remainingSeconds })
        assertEquals(listOf(5400L, 0L, 2400L), rows.map { it.budgetSeconds })
        assertTrue(rows.all { it.quality == QuotaDashboard.Quality.CURRENT })
    }
    @Test fun usedBeyondAdjustedBudgetClampsToZero() {
        val config = cfg(group("Games", 30, -10))
        val row = QuotaDashboard.groups(config, today, epoch, mapOf("Games" to 1800),
            epoch, emptyMap(), epoch).single()
        assertEquals(1200L, row.budgetSeconds)
        assertEquals(0L, row.remainingSeconds)
    }
    @Test fun missingDataIsNotZeroUsage() {
        val config = cfg(group("Games", 30), group("Zero", 0))
        val rows = QuotaDashboard.groups(config, today, epoch, null, 0L, emptyMap(), epoch)
        assertEquals(QuotaDashboard.Quality.UNKNOWN, rows[0].quality)
        assertNull(rows[0].remainingSeconds)
        assertEquals(0L, rows[1].remainingSeconds)
        assertNull(QuotaDashboard.groups(config, today, epoch, emptyMap(), epoch,
            null, 0L)[0].remainingSeconds)
    }
    @Test fun staleLocalOrRemoteRemainsAnEstimate() {
        val config = cfg(group("Games", 30))
        assertEquals(QuotaDashboard.Quality.ESTIMATE, QuotaDashboard.groups(config,
            today, epoch, emptyMap(), epoch - 121000, emptyMap(), epoch).single().quality)
        assertEquals(QuotaDashboard.Quality.ESTIMATE, QuotaDashboard.groups(config,
            today, epoch, emptyMap(), epoch, emptyMap(), epoch - 91000).single().quality)
    }
    @Test fun hardBlockedGroupIsHiddenEvenIfItHasAQuotaAndIsRenamed() {
        val games = group("Games", 0).copy(builtin = "games")
        val hardBlock = group("renamed", 30).copy(builtin = "blocked")
        val custom = group("Blocked", 15)
        val rows = QuotaDashboard.groups(cfg(games, hardBlock, custom), today, epoch,
            emptyMap(), epoch, emptyMap(), epoch)
        assertEquals(listOf("Games", "Blocked"), rows.map { it.id })
        assertEquals("games", rows[0].builtin)
        assertEquals(0L, rows[0].remainingSeconds)
        assertEquals(900L, rows[1].remainingSeconds)
        assertNull(rows[1].builtin)
    }
}
