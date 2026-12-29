package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AegisVpnProxyForwardTest {

    private fun basicHeader(user: String, pass: String): String {
        val b64 = Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))
        return "Basic $b64"
    }

    @Test
    fun pipelinedTwoGetsForwardOnlyRequestOneZeroSecretLeakNoEarlyFinAndForceClose() {
        val secret1 = "secret_token_one_123456"
        val secret2 = "TOP_SECRET_PIPELINE_CRED_999"
        val auth1 = basicHeader("aegis", secret1)
        val auth2 = basicHeader("aegis", secret2)

        val pipelinedWire = (
            "GET http://deb.debian.org/debian/pool/pkg1.deb HTTP/1.1\r\n" +
                "Host: deb.debian.org\r\n" +
                "Proxy-Authorization: $auth1\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "Connection: keep-alive\r\n" +
                "\r\n" +
                "GET http://deb.debian.org/debian/pool/pkg2.deb HTTP/1.1\r\n" +
                "Host: deb.debian.org\r\n" +
                "Proxy-Authorization: $auth2\r\n" +
                "\r\n"
            ).toByteArray(Charsets.ISO_8859_1)

        val upstreamReceived = AtomicReference("")
        val sawEarlyFin = AtomicBoolean(false)
        val sawUnexpectedExtraBytes = AtomicBoolean(false)
        val exec = Executors.newSingleThreadExecutor()

        ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { ss ->
            val serverFuture = exec.submit {
                ss.accept().use { s ->
                    s.soTimeout = 150
                    val sIn = s.getInputStream()
                    val headBuf = ByteArrayOutputStream()
                    while (true) {
                        val b = sIn.read()
                        if (b < 0) break
                        headBuf.write(b)
                        val str = headBuf.toString(Charsets.ISO_8859_1.name())
                        if (str.endsWith("\r\n\r\n")) break
                    }
                    upstreamReceived.set(headBuf.toString(Charsets.ISO_8859_1.name()))

                    // Wait 150ms like Fastly/Varnish/nginx CDN before replying:
                    // MUST hit SocketTimeoutException (neither extra pipelined bytes NOR premature FIN EOF)!
                    try {
                        val probe = sIn.read()
                        if (probe < 0) sawEarlyFin.set(true) else sawUnexpectedExtraBytes.set(true)
                    } catch (_: SocketTimeoutException) {
                        // Expected: write half remains open and silent!
                    }

                    val resp = "HTTP/1.1 200 OK\r\n" +
                        "Connection: keep-alive\r\n" +
                        "Keep-Alive: timeout=5, max=100\r\n" +
                        "Proxy-Connection: keep-alive\r\n" +
                        "Content-Length: 9\r\n" +
                        "\r\n" +
                        "PKG1-BODY"
                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    s.getOutputStream().flush()
                }
            }

            val clientIn = BufferedInputStream(ByteArrayInputStream(pipelinedWire))
            val clientOut = ByteArrayOutputStream()
            val req1 = AegisVpnProxyHttp.parseStrictHttpRequest(clientIn)
            assertNotNull(req1)

            Socket("127.0.0.1", ss.localPort).use { upstream ->
                upstream.soTimeout = 2000
                val ok = AegisVpnProxyHttp.forwardSingleHttpRequest(
                    inp = clientIn,
                    out = clientOut,
                    upstream = upstream,
                    req = req1!!,
                    path = "/debian/pool/pkg1.deb",
                )
                assertTrue(ok)
            }
            serverFuture.get(5, TimeUnit.SECONDS)

            val sentToUpstream = upstreamReceived.get()
            assertTrue("Upstream must receive Request #1: $sentToUpstream", sentToUpstream.startsWith("GET /debian/pool/pkg1.deb HTTP/1.1\r\n"))
            assertTrue("Upstream request must enforce Connection: close", sentToUpstream.contains("Connection: close\r\n\r\n"))
            assertFalse("Request #2 must NEVER leak to upstream", sentToUpstream.contains("pkg2.deb"))
            assertFalse("Proxy-Authorization must NEVER leak to upstream", sentToUpstream.contains("Proxy-Authorization", ignoreCase = true))
            assertFalse("Secret #1 must NEVER leak", sentToUpstream.contains(secret1))
            assertFalse("Secret #2 must NEVER leak", sentToUpstream.contains(secret2))
            assertFalse("Must NOT send premature TCP FIN before response completes (Fastly/Varnish safety)", sawEarlyFin.get())
            assertFalse("No extra pipelined bytes may reach upstream", sawUnexpectedExtraBytes.get())

            val clientResp = clientOut.toString(Charsets.ISO_8859_1.name())
            assertTrue("Client must receive 200 OK", clientResp.startsWith("HTTP/1.1 200 OK\r\n"))
            assertTrue("Client response must inject Connection: close", clientResp.contains("Connection: close\r\n\r\n"))
            assertFalse("Client response must strip Keep-Alive", clientResp.contains("Keep-Alive:", ignoreCase = true))
            assertFalse("Client response must strip Proxy-Connection", clientResp.contains("Proxy-Connection:", ignoreCase = true))
            assertTrue("Client must receive complete body", clientResp.endsWith("PKG1-BODY"))
        }
        exec.shutdownNow()
    }

    @Test
    fun postForwardsExactContentLengthBytesAndDropsPipelinedTrailingRequest() {
        val body = "HELLO-WORLD"
        val pipelinedAfterBody = "GET http://example.com/smuggled HTTP/1.1\r\nProxy-Authorization: Basic bGVhaw==\r\n\r\n"
        val wire = (
            "POST http://example.com/upload HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "\r\n" +
                body +
                pipelinedAfterBody
            ).toByteArray(Charsets.ISO_8859_1)

        val clientIn = BufferedInputStream(ByteArrayInputStream(wire))
        val clientOut = ByteArrayOutputStream()
        val req = AegisVpnProxyHttp.parseStrictHttpRequest(clientIn)!!

        val upOut = ByteArrayOutputStream()
        val upResp = "HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.ISO_8859_1)
        val ok = AegisVpnProxyHttp.forwardSingleHttpStreams(
            inp = clientIn,
            out = clientOut,
            upIn = ByteArrayInputStream(upResp),
            upOut = upOut,
            req = req,
            path = "/upload",
        )
        assertTrue(ok)
        val sent = upOut.toString(Charsets.ISO_8859_1.name())
        assertTrue(sent.endsWith("\r\n\r\n$body"))
        assertFalse("Pipelined bytes after Content-Length must never reach upstream", sent.contains("smuggled"))
        assertFalse("Pipelined Proxy-Authorization must never reach upstream", sent.contains("bGVhaw=="))

        val respStr = clientOut.toString(Charsets.ISO_8859_1.name())
        assertTrue(respStr.contains("201 Created"))
        assertTrue(respStr.contains("Connection: close\r\n\r\nOK"))
    }

    @Test
    fun chunkedPostStopsAtTerminatingChunkAndStreamsInterim100ContinueCleanly() {
        val chunkedBody = "5\r\nhello\r\n6\r\n world\r\n0\r\nX-Checksum: abc\r\nProxy-Authorization: Basic secret\r\n\r\n"
        val pipelinedNext = "GET http://example.com/after-chunk HTTP/1.1\r\n\r\n"
        val wire = (
            "POST http://example.com/chunked HTTP/1.1\r\n" +
                "Host: example.com\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                chunkedBody +
                pipelinedNext
            ).toByteArray(Charsets.ISO_8859_1)

        val clientIn = BufferedInputStream(ByteArrayInputStream(wire))
        val clientOut = ByteArrayOutputStream()
        val req = AegisVpnProxyHttp.parseStrictHttpRequest(clientIn)!!

        val upOut = ByteArrayOutputStream()
        val upResp = (
            "HTTP/1.1 100 Continue\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nKeep-Alive: timeout=10\r\nContent-Length: 4\r\n\r\nDONE"
            ).toByteArray(Charsets.ISO_8859_1)

        val ok = AegisVpnProxyHttp.forwardSingleHttpStreams(
            inp = clientIn,
            out = clientOut,
            upIn = ByteArrayInputStream(upResp),
            upOut = upOut,
            req = req,
            path = "/chunked",
        )
        assertTrue(ok)
        val sent = upOut.toString(Charsets.ISO_8859_1.name())
        assertTrue(sent.contains("5\r\nhello\r\n6\r\n world\r\n0\r\nX-Checksum: abc\r\n\r\n"))
        assertFalse("Trailer Proxy-Authorization must be stripped", sent.contains("Proxy-Authorization", ignoreCase = true))
        assertFalse("Pipelined request after 0-chunk must never reach upstream", sent.contains("after-chunk"))

        val respStr = clientOut.toString(Charsets.ISO_8859_1.name())
        assertTrue("Interim 100 Continue must be forwarded", respStr.startsWith("HTTP/1.1 100 Continue\r\n\r\n"))
        assertTrue("Final response must include Connection: close and DONE", respStr.contains("Connection: close\r\n\r\nDONE"))
        assertFalse("Keep-Alive must be stripped from final response", respStr.contains("Keep-Alive:", ignoreCase = true))
    }

    @Test
    fun rejectsTeClSmugglingConflictingClNegativeClAndUnsupportedTransferEncodingWith400() {
        val tePlusCl = listOf("Transfer-Encoding" to "chunked", "Content-Length" to "5")
        val conflictingCl = listOf("Content-Length" to "5", "Content-Length" to "10")
        val negativeCl = listOf("Content-Length" to "-1")
        val nonNumericCl = listOf("Content-Length" to "+5")
        val unsupportedTe = listOf("Transfer-Encoding" to "gzip, chunked")
        val duplicateTe = listOf("Transfer-Encoding" to "chunked, chunked")

        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(tePlusCl))
        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(conflictingCl))
        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(negativeCl))
        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(nonNumericCl))
        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(unsupportedTe))
        assertNull(AegisVpnProxyHttp.parseRequestBodyFraming(duplicateTe))

        // Valid identical duplicate Content-Length or zero Content-Length are well-defined
        assertEquals(
            HttpRequestBodyFraming.FixedLength(12L),
            AegisVpnProxyHttp.parseRequestBodyFraming(listOf("Content-Length" to "12", "Content-Length" to "12")),
        )
        assertEquals(
            HttpRequestBodyFraming.None,
            AegisVpnProxyHttp.parseRequestBodyFraming(listOf("Content-Length" to "0")),
        )
        assertEquals(
            HttpRequestBodyFraming.Chunked,
            AegisVpnProxyHttp.parseRequestBodyFraming(listOf("Transfer-Encoding" to "CHUNKED")),
        )

        // End-to-end forwardSingleHttpStreams must emit 400 Bad Request and write 0 bytes to upstream
        val req = ParsedHttpProxyRequest("POST", "http://example.com/", "HTTP/1.1", tePlusCl)
        val clientOut = ByteArrayOutputStream()
        val upOut = ByteArrayOutputStream()
        val ok = AegisVpnProxyHttp.forwardSingleHttpStreams(
            inp = ByteArrayInputStream(ByteArray(0)),
            out = clientOut,
            upIn = ByteArrayInputStream(ByteArray(0)),
            upOut = upOut,
            req = req,
            path = "/",
        )
        assertFalse(ok)
        assertEquals(0, upOut.size())
        assertTrue(clientOut.toString(Charsets.ISO_8859_1.name()).startsWith("HTTP/1.1 400 Bad Request\r\n"))
    }
}
