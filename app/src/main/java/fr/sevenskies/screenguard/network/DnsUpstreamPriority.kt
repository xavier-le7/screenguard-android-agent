package fr.sevenskies.screenguard.network

/** Prefer validated physical networks; bound DNS retries during network changes. */
object DnsUpstreamPriority {
    fun order(qualities: List<Int>, maxAttempts: Int = 3): List<Int> =
        qualities.indices.sortedWith(
            compareByDescending<Int> { qualities[it] }.thenBy { it }
        ).take(maxAttempts.coerceIn(0, 4))
}
