package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class AegisDnsPacketTest {

    private fun buildDnsQuery(
        txId: Int,
        domain: String,
        rd: Boolean = true,
        qtype: Int = 1,
        qclass: Int = 1,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(if (rd) 0x01 else 0x00) // flags byte 1
        out.write(0x00) // flags byte 2
        out.write(0x00); out.write(0x01) // QDCOUNT = 1
        out.write(0x00); out.write(0x00) // ANCOUNT = 0
        out.write(0x00); out.write(0x00) // NSCOUNT = 0
        out.write(0x00); out.write(0x00) // ARCOUNT = 0
        if (domain.isNotEmpty()) {
            for (label in domain.split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                out.write(bytes.size)
                out.write(bytes)
            }
        }
        out.write(0x00) // root terminator
        out.write((qtype ushr 8) and 0xFF); out.write(qtype and 0xFF)
        out.write((qclass ushr 8) and 0xFF); out.write(qclass and 0xFF)
        return out.toByteArray()
    }

    @Test
    fun parsesValidDnsQueryDomainName() {
        val pkt = buildDnsQuery(0x1234, "registry-1.docker.io")
        assertEquals("registry-1.docker.io", AegisDnsServer.parseQueryName(pkt))
    }

    @Test
    fun parseQueryNameRejectsTruncatedAndMalformedPackets() {
        assertNull(AegisDnsServer.parseQueryName(ByteArray(11)))
        // Valid header claiming QDCOUNT=1 but truncated mid-label
        val truncated = buildDnsQuery(0x1234, "example.com").copyOf(16)
        assertNull(AegisDnsServer.parseQueryName(truncated))
        // Compression pointer in QNAME rejected
        val ptrPkt = ByteArray(20).apply {
            this[5] = 1 // QDCOUNT=1
            this[12] = 0xC0.toByte()
            this[13] = 0x0C.toByte()
        }
        assertNull(AegisDnsServer.parseQueryName(ptrPkt))
    }

    @Test
    fun buildServFailPreservesTxIdRdBitAndQuestionSection() {
        val query = buildDnsQuery(0xABCD, "dl-cdn.alpinelinux.org", rd = true)
        val resp = AegisDnsServer.buildServFail(query)

        assertEquals(query.size, resp.size)
        assertEquals(0xAB.toByte(), resp[0])
        assertEquals(0xCD.toByte(), resp[1])
        // QR=1 (0x80) | RD=1 (0x01)
        assertEquals(0x81.toByte(), resp[2])
        // RA=1 (0x80) | RCODE=SERVFAIL (0x02)
        assertEquals(0x82.toByte(), resp[3])
        // QDCOUNT preserved = 1; AN/NS/AR zeroed
        assertEquals(0, resp[4].toInt() and 0xFF)
        assertEquals(1, resp[5].toInt() and 0xFF)
        for (i in 6 until 12) assertEquals(0, resp[i].toInt())
        assertEquals("dl-cdn.alpinelinux.org", AegisDnsServer.parseQueryName(resp))
    }

    @Test
    fun buildServFailPreservesZeroRdBitWhenClientClearedRd() {
        val query = buildDnsQuery(0x0042, "example.org", rd = false)
        val resp = AegisDnsServer.buildServFail(query)
        assertEquals(0x80.toByte(), resp[2]) // QR=1, RD=0
        assertEquals(0x82.toByte(), resp[3]) // RA=1, RCODE=2
    }

    @Test
    fun buildServFailDropsAdditionalRecordsAndTruncatesToEndOfQuestion() {
        val base = buildDnsQuery(0x2222, "api.github.com")
        // Simulate EDNS0 OPT additional record appended after Question
        val withExtra = base + ByteArray(24) { 0x7F }
        withExtra[11] = 1 // ARCOUNT = 1

        val resp = AegisDnsServer.buildServFail(withExtra)
        assertEquals(base.size, resp.size)
        assertEquals(0, resp[11].toInt())
    }

    @Test
    fun buildServFailFallsBackToZeroQdCountOnMalformedQuestion() {
        val broken = ByteArray(16).apply {
            this[0] = 0x55
            this[1] = 0x66
            this[2] = 0x01
            this[5] = 1 // QDCOUNT=1
            this[12] = 63 // claims 63-byte label that exceeds packet size
        }
        val resp = AegisDnsServer.buildServFail(broken)
        assertEquals(12, resp.size)
        assertEquals(0x55.toByte(), resp[0])
        assertEquals(0x66.toByte(), resp[1])
        assertEquals(0, resp[4].toInt())
        assertEquals(0, resp[5].toInt())
        assertEquals(0x82.toByte(), resp[3])
    }

    @Test
    fun buildServFailHandlesSubHeaderShortInputSafelyWithoutOutOfBounds() {
        val resp = AegisDnsServer.buildServFail(ByteArray(4))
        assertEquals(12, resp.size)
        assertTrue((resp[2].toInt() and 0x80) != 0)
        assertEquals(0x82.toByte(), resp[3])
    }
}
