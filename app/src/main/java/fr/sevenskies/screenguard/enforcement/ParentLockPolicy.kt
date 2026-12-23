package fr.sevenskies.screenguard.enforcement

import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/** Parent-set pause in ScreenGuard 0.10.22, independent of screen-time adjustments. */
object ParentLockPolicy {
    data class Lock(val untilEpochSeconds: Long?) {
        fun isActive(nowEpochSeconds: Long): Boolean =
            untilEpochSeconds == null || nowEpochSeconds < untilEpochSeconds
    }

    fun fromUserConfig(user: JSONObject): Lock? {
        val raw = user.opt("parent_lock")
        if (raw !is JSONObject) return null
        if (!raw.has("until") || raw.isNull("until")) return Lock(null)
        val until = raw.opt("until")
        if (until !is Number) return null
        val value = until.toLong()
        if (value <= 0L || until.toDouble() != value.toDouble()) return null
        return Lock(value)
    }

    /** Undo a cached parent lock without rewriting real quota or other lock reasons. */
    fun projectEnforcement(received: String, remainingMinutes: Int, wasParent: Boolean): String =
        if (wasParent && received == "lock" && remainingMinutes > 0) "allow" else received

    /** Best-effort offline schedule projection in the tablet's local timezone. */
    fun scheduleAllows(config: JSONObject, day: LocalDate, time: LocalTime,
                       nowEpochSeconds: Long = day.atTime(time).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()): Boolean {
        val extra = config.optJSONArray("extra_windows")
        if (extra != null) for (i in 0 until extra.length()) {
            val span = extra.optJSONObject(i) ?: continue
            val start = span.optLong("start", Long.MAX_VALUE)
            val end = span.optLong("end", Long.MIN_VALUE)
            if (start <= nowEpochSeconds && nowEpochSeconds < end &&
                start >= day.atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond() &&
                end <= day.plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond())
                return true
        }
        val schedules = config.optJSONArray("schedules") ?: return true
        if (schedules.length() == 0) return true
        val weekday = day.dayOfWeek.value - 1
        for (i in 0 until schedules.length()) {
            val item = schedules.optJSONObject(i) ?: continue
            if (item.optInt("day_of_week", -1) != weekday) continue
            val start = runCatching { LocalTime.parse(item.getString("start_time")) }.getOrNull()
                ?: continue
            val end = runCatching { LocalTime.parse(item.getString("end_time")) }.getOrNull()
                ?: continue
            if (!time.isBefore(start) && time.isBefore(end)) return true
        }
        return false
    }
}
