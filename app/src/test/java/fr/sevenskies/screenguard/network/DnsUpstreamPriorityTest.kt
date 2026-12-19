package fr.sevenskies.screenguard.network

import org.junit.Assert.*
import org.junit.Test

class DnsUpstreamPriorityTest {
    @Test fun validatedThenInternetThenLocal() {
        assertEquals(listOf(2, 3, 1),
            DnsUpstreamPriority.order(listOf(0, 1, 2, 2, 0), 3))
    }
    @Test fun tieOrderAndRetryLimitAreStable() {
        assertEquals(listOf(0, 1, 2), DnsUpstreamPriority.order(listOf(2, 2, 2, 2)))
        assertEquals(emptyList<Int>(), DnsUpstreamPriority.order(emptyList()))
        assertEquals(emptyList<Int>(), DnsUpstreamPriority.order(listOf(2), 0))
    }
}
