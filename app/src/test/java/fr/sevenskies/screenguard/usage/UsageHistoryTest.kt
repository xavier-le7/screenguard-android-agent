package fr.sevenskies.screenguard.usage

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class UsageHistoryTest {
    @Test fun historyKeepsUnknownDaysDistinctFromRecordedZeroAndExcludesOtherDates() {
        val today = LocalDate.of(2026, 12, 23)
        val rows = UsageHistory.lastSevenDays(mapOf(
            "2026-12-16" to 999L, "2026-12-17" to 0L, "2026-12-23" to 120L,
            "2026-12-24" to 999L), today)
        assertEquals(7, rows.size)
        assertEquals(today.minusDays(6), rows.first().date)
        assertEquals(0L, rows.first().seconds)
        assertNull(rows[1].seconds)
        assertEquals(120L, rows.last().seconds)
    }
}
