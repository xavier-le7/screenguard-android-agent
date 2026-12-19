package fr.sevenskies.screenguard.network

/**
 * Upstream 0.10.27 parity: a server that accepts WebSocket, then immediately
 * rejects agent_hello must NOT reset reconnection backoff on every onOpen.
 * Pure policy uses monotonic elapsed milliseconds, not wall-clock time.
 */
object ReconnectBackoff {
    const val STABLE_AFTER_MILLIS = 60_000L
    private val stages = longArrayOf(5, 10, 30, 60, 120, 300)

    data class Decision(val delaySeconds: Long, val nextIndex: Int)

    fun afterDisconnect(previousIndex: Int, sessionUptimeMillis: Long): Decision {
        val stage = if (sessionUptimeMillis >= STABLE_AFTER_MILLIS) {
            0
        } else {
            previousIndex.coerceIn(0, stages.lastIndex)
        }
        return Decision(stages[stage], (stage + 1).coerceAtMost(stages.lastIndex))
    }

    /** Only genuine network recovery can bypass a pending scheduled retry. */
    fun mayRefresh(nowMillis: Long, notBeforeMillis: Long, networkRecovered: Boolean): Boolean =
        networkRecovered || nowMillis >= notBeforeMillis
}
