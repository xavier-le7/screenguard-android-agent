package fr.sevenskies.screenguard.i18n

/**
 * Match the official parent's builtinGroupLabel: translate an unrenamed
 * predefined group only. IDs, custom groups and parent-defined names are unchanged.
 */
object BuiltinGroupLabel {
    enum class Key { GAMES, BROWSERS, TOOLS, SYSTEM, BLOCKED }

    fun key(builtin: String?, name: String): Key? = when (builtin) {
        "games" -> Key.GAMES.takeIf { name == "Games" }
        "browsers" -> Key.BROWSERS.takeIf { name == "Web browsers" }
        "tools" -> Key.TOOLS.takeIf { name == "Tools" }
        "system" -> Key.SYSTEM.takeIf { name == "System" }
        "blocked" -> Key.BLOCKED.takeIf { name == "Blocked" }
        else -> null
    }
}
