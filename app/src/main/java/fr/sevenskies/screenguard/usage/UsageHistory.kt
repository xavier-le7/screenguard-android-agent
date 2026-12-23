package fr.sevenskies.screenguard.usage

import java.time.LocalDate

/** Local device history, not a reconstruction of all devices' shared quota. */
object UsageHistory {
    data class Day(val date: LocalDate, val seconds: Long?)

    fun lastSevenDays(records: Map<String, Long>, today: LocalDate): List<Day> =
        (6L downTo 0L).map { offset ->
            val day = today.minusDays(offset)
            Day(day, records[day.toString()]?.coerceAtLeast(0L))
        }
}
