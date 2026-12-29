package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.Base64

class AegisVpnProxyProtocolTest {

    private val expectedPass = "0123456789abcdef0123456789abcdef"

    private fun basicHeader(user: String, pass: String): String {
        val b64 = Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))
        return "Basic $b64"
    }

    @Test
    fun parsesValidHttpConnectRequestAndVerifiesBasicAuth() {
        val raw = "CONNECT example.com:443 HTTP/1.1\r\n" +
            "Host: example.com:443\r\n" +
            "Proxy-Authorization: ${basicHeader("aegis", expectedPass)}\r\n" +
            "\r\n"
        val req = AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1)))
        assertNotNull(req)
        assertEquals("CONNECT", req!!.method)
        assertEquals("example.com:443", req.target)
        assertEquals("HTTP/1.1", req.version)
        assertTrue(AegisVpnProxy.verifyBasicProxyAuth(req.headers, expectedPass))
    }

    @Test
    fun rejectsWrongPasswordOrWrongUserInConstantTimeCheck() {
        val wrongPass = listOf("Proxy-Authorization" to basicHeader("aegis", "wrong_password_1234567890123456"))
        val wrongUser = listOf("Proxy-Authorization" to basicHeader("root", expectedPass))
        val emptyExpected = listOf("Proxy-Authorization" to basicHeader("aegis", ""))

        assertFalse(AegisVpnProxy.verifyBasicProxyAuth(wrongPass, expectedPass))
        assertFalse(AegisVpnProxy.verifyBasicProxyAuth(wrongUser, expectedPass))
        assertFalse(AegisVpnProxy.verifyBasicProxyAuth(emptyExpected, ""))
        assertFalse(AegisVpnProxy.verifyBasicProxyAuth(emptyList(), expectedPass))
    }

    @Test
    fun rejectsRfc9112SmugglingBareLfBareCrAndNulByte() {
        val bareLf = "CONNECT example.com:443 HTTP/1.1\nHost: example.com\n\n"
        val bareCr = "CONNECT example.com:443 HTTP/1.1\rHost: example.com\r\r"
        val nulByte = "CONNECT example.com:443 HTTP/1.1\r\nHost: ex\u0000ample.com\r\n\r\n"

        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(bareLf.toByteArray(Charsets.ISO_8859_1))))
        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(bareCr.toByteArray(Charsets.ISO_8859_1))))
        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(nulByte.toByteArray(Charsets.ISO_8859_1))))
    }

    @Test
    fun rejectsObsFoldAndWhitespaceBeforeColonInHeaders() {
        // Whitespace before ':' can bypass naive Proxy-Authorization stripping
        val spaceBeforeColon = "GET http://example.com/ HTTP/1.1\r\n" +
            "Proxy-Authorization : ${basicHeader("aegis", expectedPass)}\r\n\r\n"
        val obsFold = "GET http://example.com/ HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            " continued-header\r\n\r\n"
        val badVersion = "CONNECT example.com:443 HTTP/2.0\r\nHost: example.com\r\n\r\n"

        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(spaceBeforeColon.toByteArray())))
        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(obsFold.toByteArray())))
        assertNull(AegisVpnProxy.parseStrictHttpRequest(ByteArrayInputStream(badVersion.toByteArray())))
    }

    @Test
    fun stripsProxyAuthorizationAndHopByHopHeadersOnForwarding() {
        val headers = listOf(
            "Host" to "dl-cdn.alpinelinux.org",
            "Proxy-Authorization" to basicHeader("aegis", expectedPass),
            "Proxy-Connection" to "keep-alive",
            "Connection" to "keep-alive, X-Custom-Hop, Content-Length",
            "X-Custom-Hop" to "strip-me",
            "Content-Length" to "42",
            "User-Agent" to "apk-tools",
        )
        val rebuilt = AegisVpnProxy.rebuildForwardRequestHead("GET", "/alpine/v3.21", "HTTP/1.1", headers)
        assertTrue(rebuilt.startsWith("GET /alpine/v3.21 HTTP/1.1\r\n"))
        assertFalse(rebuilt.contains("Proxy-Authorization", ignoreCase = true))
        assertFalse(rebuilt.contains("Proxy-Connection", ignoreCase = true))
        assertFalse(rebuilt.contains("X-Custom-Hop", ignoreCase = true))
        assertTrue(rebuilt.contains("Content-Length: 42\r\n"))
        assertTrue(rebuilt.contains("User-Agent: apk-tools\r\n"))
        assertTrue(rebuilt.endsWith("Connection: close\r\n\r\n"))
    }

    @Test
    fun parsesIpv4Ipv6BracketedAndDefaultPorts() {
        assertEquals("example.com" to 443, AegisVpnProxy.parseHostPort("example.com:443", 80))
        assertEquals("example.com" to 443, AegisVpnProxy.parseHostPort("example.com", 443))
        assertEquals("2606:4700::1111" to 8443, AegisVpnProxy.parseHostPort("[2606:4700::1111]:8443", 443))
        assertEquals("2606:4700::1111" to 443, AegisVpnProxy.parseHostPort("[2606:4700::1111]", 443))
        assertNull(AegisVpnProxy.parseHostPort("[unclosed", 443))
        assertNull(AegisVpnProxy.parseHostPort("example.com:notaport", 443))
    }

    @Test
    fun socks5RejectsNoAuthOnlyClients() {
        val inp = ByteArrayInputStream(byteArrayOf(0x05, 0x01, 0x00)) // only NO_AUTH (0x00)
        val out = ByteArrayOutputStream()
        val parsed = AegisVpnProxy.performSocks5HandshakeAndParseConnect(inp, out, expectedPass)
        assertNull(parsed)
        assertArrayEquals(byteArrayOf(0x05, 0xFF.toByte()), out.toByteArray())
    }

    @Test
    fun socks5RejectsInvalidUsernamePassword() {
        val stream = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x05, 0x02, 0x00, 0x02)) // offers NO_AUTH + USERPASS
            write(byteArrayOf(0x01, 5))
            write("aegis".toByteArray())
            write(byteArrayOf(5))
            write("wrong".toByteArray())
        }
        val out = ByteArrayOutputStream()
        val parsed = AegisVpnProxy.performSocks5HandshakeAndParseConnect(
            ByteArrayInputStream(stream.toByteArray()),
            out,
            expectedPass,
        )
        assertNull(parsed)
        // Server selects method 0x02, then auth status 0x01 (failure)
        assertArrayEquals(byteArrayOf(0x05, 0x02, 0x01, 0x01), out.toByteArray())
    }

    @Test
    fun socks5ParsesDomainAndIpv4ConnectRequestsAfterAuth() {
        val host = "registry-1.docker.io"
        val stream = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x05, 0x01, 0x02))
            write(byteArrayOf(0x01, 5))
            write("aegis".toByteArray())
            write(byteArrayOf(expectedPass.length.toByte()))
            write(expectedPass.toByteArray())
            // VER=5, CMD=1 (CONNECT), RSV=0, ATYP=3 (DOMAIN)
            write(byteArrayOf(0x05, 0x01, 0x00, 0x03, host.length.toByte()))
            write(host.toByteArray())
            write(byteArrayOf(0x01, 0xBB.toByte())) // port 443
        }
        val out = ByteArrayOutputStream()
        val parsed = AegisVpnProxy.performSocks5HandshakeAndParseConnect(
            ByteArrayInputStream(stream.toByteArray()),
            out,
            expectedPass,
        )
        assertNotNull(parsed)
        assertEquals(host, parsed!!.host)
        assertEquals(443, parsed.port)
        assertArrayEquals(byteArrayOf(0x05, 0x02, 0x01, 0x00), out.toByteArray())
    }

    @Test
    fun socks5RejectsUnsupportedUdpAssociateCommand() {
        val stream = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x05, 0x01, 0x02))
            write(byteArrayOf(0x01, 5))
            write("aegis".toByteArray())
            write(byteArrayOf(expectedPass.length.toByte()))
            write(expectedPass.toByteArray())
            // CMD=0x03 (UDP ASSOCIATE) MUST be rejected with REP=0x07
            write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        }
        val out = ByteArrayOutputStream()
        val parsed = AegisVpnProxy.performSocks5HandshakeAndParseConnect(
            ByteArrayInputStream(stream.toByteArray()),
            out,
            expectedPass,
        )
        assertNull(parsed)
        val reply = out.toByteArray()
        assertEquals(0x07.toByte(), reply[5])
    }

    @Test
    fun antiSsrfBlocksLoopbackAndMetadataViaLocalNetworkGuard() {
        assertTrue(LocalNetworkGuard.isDisallowedAddress(InetAddress.getByName("127.0.0.1"), checkLocalInterfaces = false))
        assertTrue(LocalNetworkGuard.isDisallowedAddress(InetAddress.getByName("169.254.169.254"), checkLocalInterfaces = false))
        assertFalse(LocalNetworkGuard.isDisallowedAddress(InetAddress.getByName("1.1.1.1"), checkLocalInterfaces = false))
    }

    @Test
    fun socks5AllowsNoAuthOnlyOnAuthenticatedUnixBridgeAndNeverOnTcp() {
        val host = "mozilla.org"
        val makeStream = {
            ByteArrayOutputStream().apply {
                write(byteArrayOf(0x05, 0x01, 0x00)) // ONLY NO_AUTH (0x00)
                write(byteArrayOf(0x05, 0x01, 0x00, 0x03, host.length.toByte()))
                write(host.toByteArray())
                write(byteArrayOf(0x01, 0xBB.toByte())) // port 443
            }.toByteArray()
        }

        // TCP (requireAuth = true): MUST reject NO_AUTH with 0xFF
        val tcpOut = ByteArrayOutputStream()
        assertNull(
            AegisVpnProxy.performSocks5HandshakeAndParseConnect(
                ByteArrayInputStream(makeStream()),
                tcpOut,
                expectedPass,
                requireAuth = true,
            )
        )
        assertArrayEquals(byteArrayOf(0x05, 0xFF.toByte()), tcpOut.toByteArray())

        // Authenticated Unix bridge (requireAuth = false): accepts 0x00 and parses target cleanly
        val unixOut = ByteArrayOutputStream()
        val parsed = AegisVpnProxy.performSocks5HandshakeAndParseConnect(
            ByteArrayInputStream(makeStream()),
            unixOut,
            expectedPass,
            requireAuth = false,
        )
        assertNotNull(parsed)
        assertEquals(host, parsed!!.host)
        assertEquals(443, parsed.port)
        assertArrayEquals(byteArrayOf(0x05, 0x00), unixOut.toByteArray())
    }

    @Test
    fun unixBridgeMutualHandshakeAcceptsExact64ByteTokenAndRejectsMismatch() {
        val expected = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            .toByteArray(Charsets.US_ASCII)
        val okOut = ByteArrayOutputStream()
        assertTrue(AegisVpnProxy.performUnixBridgeHandshake(ByteArrayInputStream(expected), okOut, expected))
        assertArrayEquals(expected, okOut.toByteArray())

        val badTok = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            .toByteArray(Charsets.US_ASCII)
        val badOut = ByteArrayOutputStream()
        assertFalse(AegisVpnProxy.performUnixBridgeHandshake(ByteArrayInputStream(badTok), badOut, expected))
        assertEquals(0, badOut.size())

        val shortOut = ByteArrayOutputStream()
        assertFalse(AegisVpnProxy.performUnixBridgeHandshake(ByteArrayInputStream("short".toByteArray()), shortOut, expected))
        assertEquals(0, shortOut.size())
    }
}
