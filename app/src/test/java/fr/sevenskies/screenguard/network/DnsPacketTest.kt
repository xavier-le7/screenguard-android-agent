package fr.sevenskies.screenguard.network

import org.junit.Assert.*
import org.junit.Test

class DnsPacketTest {
    private fun packet(): ByteArray {
        val dns = byteArrayOf(
            0x12,0x34, 0x01,0x00, 0x00,0x01, 0x00,0x00, 0x00,0x00, 0x00,0x00,
            0x07, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00,
            0x00,0x01, 0x00,0x01
        )
        val p = ByteArray(28 + dns.size)
        p[0] = 0x45
        p[2] = (p.size shr 8).toByte(); p[3] = p.size.toByte()
        p[8] = 64; p[9] = 17
        byteArrayOf(10,44,0,2).copyInto(p, 12)
        byteArrayOf(10,44,0,1).copyInto(p, 16)
        p[20] = 0x17; p[21] = 0x70
        p[22] = 0; p[23] = 53
        p[24] = ((dns.size+8) shr 8).toByte(); p[25] = (dns.size+8).toByte()
        dns.copyInto(p, 28)
        return p
    }

    @Test fun parseAndRespondNxDomain() {
        val p = packet()
        val q = DnsPacket.parse(p, p.size)
        assertNotNull(q)
        assertEquals("example.com", q!!.domain)
        val dns = DnsPacket.errorDns(q.dns, 3)
        assertEquals(3, dns[3].toInt() and 15)
        val response = DnsPacket.response(q, dns)
        assertNotNull(response)
        assertEquals(53, response!![21].toInt() and 255)
        assertEquals(0x17, response[22].toInt() and 255)
        assertEquals(10, response[12].toInt() and 255)
    }

    @Test fun rejectsMalformedUdpAndDns() {
        val p = packet()
        p[23] = 54
        assertNull(DnsPacket.parse(p, p.size))
        assertNull(DnsPacket.parse(byteArrayOf(0), 1))
    }

    private fun ednsQuery(doBit: Boolean = false): ByteArray {
        val p = packet()
        val dns = p.copyOfRange(28, p.size)
        dns[11] = 1
        return dns + byteArrayOf(
            0, 0, 41, 4, 0xd0.toByte(), 0, 0,
            if (doBit) 0x80.toByte() else 0, 0, 0, 12,
            0, 10, 0, 8, 1, 2, 3, 4, 5, 6, 7, 8
        )
    }

    private fun count(message: ByteArray, index: Int) =
        ((message[index].toInt() and 255) shl 8) or
            (message[index + 1].toInt() and 255)

    @Test fun ednsNxdomainHasMinimalOptAndNoCookie() {
        val query = ednsQuery()
        val answer = DnsPacket.errorDns(query, 3)
        assertEquals(3, answer[3].toInt() and 15)
        assertEquals(1, count(answer, 4))
        assertEquals(0, count(answer, 6))
        assertEquals(0, count(answer, 8))
        assertEquals(1, count(answer, 10))
        assertEquals(query.size - 12, answer.size)
        assertArrayEquals(query.copyOfRange(12, query.size - 23),
            answer.copyOfRange(12, answer.size - 11))
        assertArrayEquals(
            byteArrayOf(0, 0, 41, 4, 0xd0.toByte(), 0, 0, 0, 0, 0, 0),
            answer.copyOfRange(answer.size - 11, answer.size))
        assertEquals(0x80, answer[3].toInt() and 0x80)
        assertEquals(1, answer[2].toInt() and 1)
    }

    @Test fun ednsNxdomainPreservesDoBitAndDropsOptions() {
        val a = DnsPacket.errorDns(ednsQuery(true), 3)
        assertEquals(0x80, a[a.size - 4].toInt() and 0x80)
        assertEquals(0, count(a, a.size - 2))
    }

    @Test fun servfailEdnsIsAlsoWellFormed() {
        val a = DnsPacket.errorDns(ednsQuery(true), 2)
        assertEquals(2, a[3].toInt() and 15)
        assertEquals(1, count(a, 10))
        assertEquals(0, count(a, a.size - 2))
    }

    @Test fun truncatedEdnsDoesNotCrashOrLeakTrailingData() {
        val q = ednsQuery()
        val truncated = q.copyOf(q.size - 3)
        val a = DnsPacket.errorDns(truncated, 3)
        assertEquals(0, count(a, 10))
        assertEquals(packet().size - 28, a.size)
    }

    @Test fun plainQueryRemainsWithoutAdditionalOpt() {
        val p = packet()
        val q = p.copyOfRange(28, p.size)
        val a = DnsPacket.errorDns(q, 3)
        assertEquals(0, count(a, 10))
        assertEquals(q.size, a.size)
    }
}
