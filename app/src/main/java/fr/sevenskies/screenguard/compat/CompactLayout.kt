package fr.sevenskies.screenguard.compat

/** Use the available Android window size, not the device model or pixel count. */
object CompactLayout {
    fun isCompact(widthDp: Int, heightDp: Int): Boolean =
        widthDp in 1..399 || heightDp in 1..439
}
