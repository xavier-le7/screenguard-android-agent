package fr.sevenskies.screenguard.enforcement

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ParentLockPolicyTest {
    @Test fun missingOrNullFieldIsNotLocked() {
        assertNull(ParentLockPolicy.fromUserConfig(JSONObject()))
        assertNull(ParentLockPolicy.fromUserConfig(JSONObject().put("parent_lock", JSONObject.NULL)))
    }

    @Test fun lockUntilUnlockedAndExactAbsoluteExpiry() {
        val indefinite = ParentLockPolicy.fromUserConfig(
            JSONObject().put("parent_lock", JSONObject()))!!
        assertTrue(indefinite.isActive(Long.MAX_VALUE))
        val timed = ParentLockPolicy.fromUserConfig(
            JSONObject().put("parent_lock", JSONObject().put("until", 1800000000L)))!!
        assertTrue(timed.isActive(1799999999L))
        assertFalse(timed.isActive(1800000000L))
    }

    @Test fun invalidEndDoesNotCreatePermanentLock() {
        assertNull(ParentLockPolicy.fromUserConfig(
            JSONObject().put("parent_lock", JSONObject().put("until", "invalid"))))
        assertNull(ParentLockPolicy.fromUserConfig(
            JSONObject().put("parent_lock", JSONObject().put("until", -1))))
    }

    @Test fun clearingParentLockRestoresSavedMinutes() {
        val projected = ParentLockPolicy.projectEnforcement("lock", 75, true)
        val date = LocalDate.of(2026, 12, 2)
        val s = EnforcementPolicy.Snapshot(date, 75, projected, 120, null, listOf(15, 5, 1))
        val result = EnforcementPolicy.evaluate(s, date, LocalTime.of(18, 30), 120)
        assertEquals(EnforcementPolicy.Mode.ALLOW, result.mode)
        assertEquals(4500L, result.secondsRemaining)
        assertEquals("lock", ParentLockPolicy.projectEnforcement("lock", 0, true))
        assertEquals("lock", ParentLockPolicy.projectEnforcement("lock", 75, false))
    }

    @Test fun scheduledWindowStillAppliesAfterParentUnlock() {
        val monday = LocalDate.of(2026, 12, 7)
        val c = JSONObject().put("schedules", JSONArray().put(
            JSONObject().put("day_of_week", 0)
                .put("start_time", "08:00:00").put("end_time", "20:00:00")))
        assertTrue(ParentLockPolicy.scheduleAllows(c, monday, LocalTime.of(10, 0)))
        assertFalse(ParentLockPolicy.scheduleAllows(c, monday, LocalTime.of(20, 0)))
        assertFalse(ParentLockPolicy.scheduleAllows(c, monday.plusDays(1), LocalTime.NOON))
        assertTrue(ParentLockPolicy.scheduleAllows(JSONObject(), monday, LocalTime.MIDNIGHT))
    }
}
