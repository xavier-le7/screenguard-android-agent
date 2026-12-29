package fr.sevenskies.screenguard.i18n

import org.junit.Assert.*
import org.junit.Test

class BuiltinGroupLabelTest {
    @Test fun defaultPredefinedNamesMatchOfficialParentClient() {
        assertEquals(BuiltinGroupLabel.Key.GAMES, BuiltinGroupLabel.key("games", "Games"))
        assertEquals(BuiltinGroupLabel.Key.BROWSERS, BuiltinGroupLabel.key("browsers", "Web browsers"))
        assertEquals(BuiltinGroupLabel.Key.TOOLS, BuiltinGroupLabel.key("tools", "Tools"))
        assertEquals(BuiltinGroupLabel.Key.SYSTEM, BuiltinGroupLabel.key("system", "System"))
        assertEquals(BuiltinGroupLabel.Key.BLOCKED, BuiltinGroupLabel.key("blocked", "Blocked"))
    }

    @Test fun customAndRenamedGroupsKeepTheAssignedName() {
        assertNull(BuiltinGroupLabel.key("games", "Mes jeux"))
        assertNull(BuiltinGroupLabel.key("games", "Jeux"))
        assertNull(BuiltinGroupLabel.key(null, "Games"))
        assertNull(BuiltinGroupLabel.key(null, "Blocked"))
        assertNull(BuiltinGroupLabel.key("tools", "Games"))
        assertNull(BuiltinGroupLabel.key("unknown", "Games"))
    }
}
