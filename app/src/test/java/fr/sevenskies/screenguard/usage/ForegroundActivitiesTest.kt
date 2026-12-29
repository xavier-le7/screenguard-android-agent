package fr.sevenskies.screenguard.usage

import org.junit.Assert.*
import org.junit.Test

class ForegroundActivitiesTest {
    @Test fun latePauseOfOldActivityDoesNotClearNewActivityInSameApp() {
        val f = ForegroundActivities()
        f.resume("test.app", "Old")
        f.resume("test.app", "New")
        f.pause("test.app", "Old")
        assertEquals("test.app", f.packageName)
        assertEquals("New", f.snapshot().single().className)
        f.pause("test.app", "New")
        assertNull(f.packageName)
    }

    @Test fun onlyMostRecentResumedAppIsCounted() {
        val f = ForegroundActivities()
        f.resume("test.first", "Main")
        f.resume("test.second", "Main")
        assertEquals("test.second", f.packageName)
        f.pause("test.second", "Main")
        assertEquals("test.first", f.packageName)
    }

    @Test fun restoreAndLegacyUpgrade() {
        val f = ForegroundActivities(listOf(ForegroundActivities.Activity("test.app", null)))
        assertEquals("test.app", f.packageName)
        f.resume("test.app", "Main")
        assertEquals(1, f.snapshot().size)
        f.pause("test.app", "Old")
        val restored = ForegroundActivities(f.snapshot())
        assertEquals("test.app", restored.packageName)
        restored.clear()
        assertNull(restored.packageName)
    }

    @Test fun freshWindowHintSeedsOnlyCurrentActivityAndCanBePaused() {
        val f = ForegroundActivities()
        f.resume("test.stale", "Main")
        f.observe("test.actual")
        assertEquals(listOf(ForegroundActivities.Activity("test.actual", null)), f.snapshot())
        f.pause("test.actual", "Main")
        assertNull(f.packageName)
    }
}
