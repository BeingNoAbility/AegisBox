package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer

class AegisNetRelayBrokerTest {

    private fun buildRequest(op: Byte, instId: Int, af: Byte, ip: ByteArray, port: Int): ByteArray {
        val buf = ByteBuffer.allocate(AegisNetRelay.REQ_FRAME_BYTES)
        buf.put(op)
        buf.putInt(instId)
        buf.put(af)
        val ip16 = ByteArray(16)
        System.arraycopy(ip, 0, ip16, 0, minOf(ip.size, 16))
        buf.put(ip16)
        buf.putShort((port and 0xFFFF).toShort())
        return buf.array()
    }

    @Test
    fun parsesValidIpv4TcpAndIpv6TcpAndUdpEim24ByteRequests() {
        val v4ReqBytes = buildRequest(
            op = AegisNetRelay.OP_MINT_TCP,
            instId = 42,
            af = AegisNetRelay.AF_INET,
            ip = byteArrayOf(1, 1, 1, 1),
            port = 443,
        )
        val v4Req = AegisNetRelay.parseBrokerRequest(v4ReqBytes)
        assertNotNull(v4Req)
        assertEquals(AegisNetRelay.OP_MINT_TCP, v4Req!!.op)
        assertEquals(42, v4Req.instId)
        assertEquals(AegisNetRelay.AF_INET, v4Req.af)
        assertEquals(443, v4Req.port)
        val v4Addr = v4Req.toInetAddress()
        assertTrue(v4Addr is Inet4Address)
        assertEquals("1.1.1.1", v4Addr!!.hostAddress)

        val v6Bytes = InetAddress.getByName("2606:4700:4700::1111").address
        val v6ReqBytes = buildRequest(
            op = AegisNetRelay.OP_MINT_TCP,
            instId = 100,
            af = AegisNetRelay.AF_INET6,
            ip = v6Bytes,
            port = 8443,
        )
        val v6Req = AegisNetRelay.parseBrokerRequest(v6ReqBytes)
        assertNotNull(v6Req)
        assertEquals(AegisNetRelay.AF_INET6, v6Req!!.af)
        assertEquals(8443, v6Req.port)
        val v6Addr = v6Req.toInetAddress()
        assertTrue(v6Addr is Inet6Address)
        assertArrayEquals(v6Bytes, v6Addr!!.address)

        // UDP EIM request carries zeroed IP and port 0 (unconnected socket)
        val udpReq = AegisNetRelay.parseBrokerRequest(
            buildRequest(
                op = AegisNetRelay.OP_MINT_UDP_EIM,
                instId = 1,
                af = AegisNetRelay.AF_INET6,
                ip = ByteArray(16),
                port = 0,
            )
        )
        assertNotNull(udpReq)
        assertEquals(AegisNetRelay.OP_MINT_UDP_EIM, udpReq!!.op)
        assertEquals(0, udpReq.port)
    }

    @Test
    fun rejectsMalformedFrameSizeUnknownOpAndInvalidAf() {
        assertNull(AegisNetRelay.parseBrokerRequest(ByteArray(23)))
        assertNull(AegisNetRelay.parseBrokerRequest(ByteArray(25)))
        assertNull(AegisNetRelay.parseBrokerRequest(buildRequest(0x09, 1, AegisNetRelay.AF_INET, byteArrayOf(1, 1, 1, 1), 80)))
        assertNull(AegisNetRelay.parseBrokerRequest(buildRequest(AegisNetRelay.OP_MINT_TCP, 1, 2, byteArrayOf(1, 1, 1, 1), 80)))
    }

    @Test
    fun encodes5ByteBrokerReplyWithBigEndianGeneration() {
        val r1 = AegisNetRelay.encodeBrokerReply(AegisNetRelay.STATUS_OK, 0x01020304L)
        assertEquals(AegisNetRelay.REPLY_FRAME_BYTES, r1.size)
        assertArrayEquals(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04), r1)

        val r2 = AegisNetRelay.encodeBrokerReply(AegisNetRelay.STATUS_SSRF_BLOCKED, 0x0000_0001_FFFF_FFFEUL.toLong())
        assertArrayEquals(
            byteArrayOf(
                AegisNetRelay.STATUS_SSRF_BLOCKED,
                0xFF.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
                0xFE.toByte(),
            ),
            r2,
        )
    }

    @Test
    fun brokerAntiSsrfBlocksInternalSubnetsLoopbackAndMappedV6WhileAllowingFakeIpAndPublic() {
        fun tcpReq(af: Byte, ip: String, port: Int): BrokerMintRequest =
            AegisNetRelay.parseBrokerRequest(
                buildRequest(AegisNetRelay.OP_MINT_TCP, 1, af, InetAddress.getByName(ip).address, port)
            )!!

        // Blocked: loopback, metadata, AegisBox IPv4/IPv6 AnyIP-lo subnets, port 0, local NIC IP
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "127.0.0.1", 80), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "10.88.0.2", 80), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "169.254.169.254", 80), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "1.1.1.1", 0), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET6, "::1", 443), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET6, "fd88:ae61::2", 443), checkLocalInterfaces = false))
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET6, "fe80::1", 443), checkLocalInterfaces = false))

        // Blocked: IPv4-mapped IPv6 sent under AF_INET6
        val mappedV6 = ByteArray(16).apply {
            this[10] = 0xFF.toByte()
            this[11] = 0xFF.toByte()
            this[12] = 1; this[13] = 1; this[14] = 1; this[15] = 1
        }
        val mappedReq = AegisNetRelay.parseBrokerRequest(
            buildRequest(AegisNetRelay.OP_MINT_TCP, 1, AegisNetRelay.AF_INET6, mappedV6, 443)
        )!!
        assertTrue(AegisNetRelay.isDisallowedBrokerTarget(mappedReq, checkLocalInterfaces = false))

        // Blocked: local device NIC IP
        val localWlan = setOf(IpBytesKey(byteArrayOf(192.toByte(), 168.toByte(), 1, 55)))
        assertTrue(
            AegisNetRelay.isDisallowedBrokerTarget(
                tcpReq(AegisNetRelay.AF_INET, "192.168.1.55", 5555),
                checkLocalInterfaces = true,
                localIpsOverride = localWlan,
            )
        )

        // Allowed: Clash/Sing-box Fake-IP 198.18.0.1, public IPv4/IPv6, non-local LAN
        assertFalse(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "198.18.0.1", 443), checkLocalInterfaces = false))
        assertFalse(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET, "1.1.1.1", 443), checkLocalInterfaces = false))
        assertFalse(AegisNetRelay.isDisallowedBrokerTarget(tcpReq(AegisNetRelay.AF_INET6, "2606:4700:4700::1111", 443), checkLocalInterfaces = false))
        assertFalse(
            AegisNetRelay.isDisallowedBrokerTarget(
                tcpReq(AegisNetRelay.AF_INET, "192.168.1.1", 80),
                checkLocalInterfaces = true,
                localIpsOverride = localWlan,
            )
        )
    }
}
