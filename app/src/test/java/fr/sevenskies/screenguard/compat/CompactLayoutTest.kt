package fr.sevenskies.screenguard.compat

import org.junit.Assert.*
import org.junit.Test

class CompactLayoutTest {
    @Test fun smallDisplayUsesCompactMode() {
        assertTrue(CompactLayout.isCompact(320, 480))
        assertTrue(CompactLayout.isCompact(360, 640))
        assertTrue(CompactLayout.isCompact(480, 320))
    }

    @Test fun standardPhoneAndTabletKeepExistingLayout() {
        assertFalse(CompactLayout.isCompact(411, 820))
        assertFalse(CompactLayout.isCompact(600, 960))
        assertFalse(CompactLayout.isCompact(960, 600))
    }

    @Test fun splitWindowAndBoundariesAdapt() {
        assertTrue(CompactLayout.isCompact(399, 700))
        assertTrue(CompactLayout.isCompact(600, 439))
        assertFalse(CompactLayout.isCompact(400, 440))
        assertFalse(CompactLayout.isCompact(0, 0))
    }
}
