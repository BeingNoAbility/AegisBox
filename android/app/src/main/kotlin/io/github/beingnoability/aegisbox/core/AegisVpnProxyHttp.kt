package io.github.beingnoability.aegisbox.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64

internal data class ParsedHttpProxyRequest(
    val method: String,
    val target: String,
    val version: String,
    val headers: List<Pair<String, String>>,
)

internal sealed interface HttpRequestBodyFraming {
    data object None : HttpRequestBodyFraming
    data class FixedLength(val length: Long) : HttpRequestBodyFraming
    data object Chunked : HttpRequestBodyFraming
}

/**
 * RFC 9112 strict HTTP proxy request parser, smuggling-resistant framing validator, and
 * single-request plain-HTTP forwarder extracted from [AegisVpnProxy].
 *
 * Security & CDN Invariants:
 * 1. Never spawns a bidirectional `client -> upstream` relay for plain HTTP, so pipelined
 *    Request #2 (and any `Proxy-Authorization` credential header) can NEVER leak to upstream.
 * 2. Never calls `upstream.shutdownOutput()` after Request #1 so strict CDNs (Fastly/Varnish/nginx)
 *    never abort responses on premature TCP half-close FIN.
 * 3. Rewrites both request and response heads with `Connection: close` and strips hop-by-hop headers.
 */
internal object AegisVpnProxyHttp {
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_HEADER_LINES = 128
    private const val MAX_CHUNK_LINE_BYTES = 8 * 1024
    private const val MAX_INTERIM_RESPONSES = 8
    private const val DEFAULT_IDLE_TIMEOUT_MS = 120_000L

    fun isValidHttpToken(s: String): Boolean = s.isNotEmpty() && s.all { ch ->
        (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch in "!#$%&'*+-.^_`|~"
    }

    /** Strictly read CRLF-terminated HTTP start-line and headers (RFC 9112 §2.2 & §5.1). */
    fun readStrictHttpHeaderLines(inp: InputStream): List<String>? {
        val lines = ArrayList<String>(16)
        val lineBuf = ByteArrayOutputStream(256)
        var totalBytes = 0
        while (totalBytes < MAX_HEADER_BYTES) {
            val b = inp.read()
            if (b < 0 || b == 0 || b == '\n'.code) return null
            totalBytes++
            if (b == '\r'.code) {
                if (inp.read() != '\n'.code) return null
                totalBytes++
                if (lineBuf.size() == 0) return if (lines.isEmpty()) null else lines
                if (lines.size >= MAX_HEADER_LINES) return null
                lines.add(lineBuf.toString(Charsets.ISO_8859_1.name()))
                lineBuf.reset()
            } else {
                lineBuf.write(b)
            }
        }
        return null
    }

    fun parseStrictHttpRequest(inp: InputStream): ParsedHttpProxyRequest? {
        val lines = readStrictHttpHeaderLines(inp) ?: return null
        val reqParts = lines[0].split(" ")
        if (reqParts.size != 3) return null
        val method = reqParts[0].uppercase()
        val target = reqParts[1]
        val version = reqParts[2]
        if (!isValidHttpToken(method) || target.isEmpty() || (version != "HTTP/1.0" && version != "HTTP/1.1")) {
            return null
        }
        val parsedHeaders = ArrayList<Pair<String, String>>(lines.size)
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val rawName = line.substring(0, colon)
            if (!isValidHttpToken(rawName)) return null
            parsedHeaders.add(rawName to line.substring(colon + 1).trim())
        }
        return ParsedHttpProxyRequest(method, target, version, parsedHeaders)
    }

    fun verifyBasicProxyAuth(headers: List<Pair<String, String>>, expectedPass: String): Boolean {
        var authOk = false
        for ((name, valStr) in headers) {
            if (!name.equals("Proxy-Authorization", ignoreCase = true) ||
                !valStr.startsWith("Basic ", ignoreCase = true)
            ) continue
            val decoded = runCatching {
                String(Base64.getDecoder().decode(valStr.substring(6).trim()), Charsets.UTF_8)
            }.getOrNull() ?: continue
            val sep = decoded.indexOf(':')
            if (sep > 0) {
                authOk = AegisVpnProxy.verifyCredentials(
                    decoded.substring(0, sep),
                    decoded.substring(sep + 1),
                    expectedPass,
                )
            }
        }
        return authOk
    }

    fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val s = raw.trim()
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end <= 1) return null
            val host = s.substring(1, end)
            val port = if (end + 1 < s.length && s[end + 1] == ':') {
                s.substring(end + 2).toIntOrNull() ?: return null
            } else defaultPort
            return host to port
        }
        val colon = s.lastIndexOf(':')
        if (colon <= 0) return s to defaultPort
        val port = s.substring(colon + 1).toIntOrNull() ?: return null
        return s.substring(0, colon) to port
    }

    /**
     * Validate RFC 9112 §6.3 request body framing strictly:
     * rejects TE+CL smuggling, non-`chunked` Transfer-Encoding, and invalid/negative/conflicting CL.
     */
    fun parseRequestBodyFraming(headers: List<Pair<String, String>>): HttpRequestBodyFraming? {
        val teValues = mutableListOf<String>()
        val clValues = mutableListOf<String>()
        for ((name, value) in headers) {
            if (name.equals("Transfer-Encoding", ignoreCase = true)) teValues.add(value)
            else if (name.equals("Content-Length", ignoreCase = true)) clValues.add(value)
        }
        if (teValues.isNotEmpty() && clValues.isNotEmpty()) return null
        if (teValues.isNotEmpty()) {
            val codings = teValues.flatMap { it.split(',') }.map { it.trim().lowercase() }
            return if (codings.size == 1 && codings[0] == "chunked") HttpRequestBodyFraming.Chunked else null
        }
        if (clValues.isNotEmpty()) {
            var resolved: Long? = null
            for (raw in clValues) {
                for (part in raw.split(',')) {
                    val trimmed = part.trim()
                    if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) return null
                    val parsed = trimmed.toLongOrNull() ?: return null
                    if (parsed < 0L || (resolved != null && resolved != parsed)) return null
                    resolved = parsed
                }
            }
            val len = resolved ?: return null
            return if (len == 0L) HttpRequestBodyFraming.None else HttpRequestBodyFraming.FixedLength(len)
        }
        return HttpRequestBodyFraming.None
    }

    private fun collectHopByHopStripNames(
        headers: List<Pair<String, String>>,
        includeProxyAuth: Boolean,
    ): Set<String> = HashSet<String>().apply {
        add("connection")
        add("keep-alive")
        add("proxy-connection")
        add("upgrade")
        if (includeProxyAuth) {
            add("proxy-authorization")
            add("proxy-authenticate")
        }
        for ((name, value) in headers) {
            if (name.equals("Connection", ignoreCase = true)) {
                for (tok in value.split(',')) {
                    val t = tok.trim().lowercase()
                    if (t.isNotEmpty() && t != "content-length" && t != "transfer-encoding") add(t)
                }
            }
        }
    }

    fun rebuildForwardRequestHead(
        method: String,
        path: String,
        version: String,
        parsedHeaders: List<Pair<String, String>>,
    ): String {
        val stripNames = collectHopByHopStripNames(parsedHeaders, includeProxyAuth = true)
        return buildString {
            append("$method $path $version\r\n")
            for ((name, value) in parsedHeaders) {
                if (!stripNames.contains(name.lowercase())) append(name).append(": ").append(value).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
    }

    internal fun rebuildResponseHead(statusLine: String, rawHeaderLines: List<String>): String {
        val parsed = rawHeaderLines.mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }
        val stripNames = collectHopByHopStripNames(parsed, includeProxyAuth = false)
        return buildString {
            append(statusLine).append("\r\n")
            for ((name, value) in parsed) {
                if (!stripNames.contains(name.lowercase())) append(name).append(": ").append(value).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
    }

    fun sendHttpStatus(
        out: OutputStream,
        status: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        try {
            val head = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                for ((name, value) in extraHeaders) {
                    append(name).append(": ").append(value).append("\r\n")
                }
                append("Content-Length: 0\r\nConnection: close\r\n\r\n")
            }
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        } catch (_: Exception) {
        }
    }

    fun forwardSingleHttpRequest(
        inp: InputStream,
        out: OutputStream,
        upstream: Socket,
        req: ParsedHttpProxyRequest,
        path: String,
        isRunning: () -> Boolean = { true },
        idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    ): Boolean = forwardSingleHttpStreams(
        inp, out, upstream.getInputStream(), upstream.getOutputStream(), req, path, isRunning, idleTimeoutMs,
    )

    internal fun forwardSingleHttpStreams(
        inp: InputStream,
        out: OutputStream,
        upIn: InputStream,
        upOut: OutputStream,
        req: ParsedHttpProxyRequest,
        path: String,
        isRunning: () -> Boolean = { true },
        idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    ): Boolean {
        val framing = parseRequestBodyFraming(req.headers) ?: run {
            sendHttpStatus(out, "400 Bad Request")
            return false
        }
        val rebuilt = rebuildForwardRequestHead(req.method, path, req.version, req.headers)
        upOut.write(rebuilt.toByteArray(Charsets.ISO_8859_1))

        // Forward strictly Request #1's bounded body; NEVER spawn cIn->uOut and NEVER call shutdownOutput()!
        when (framing) {
            HttpRequestBodyFraming.None -> upOut.flush()
            is HttpRequestBodyFraming.FixedLength -> {
                copyExactBytes(inp, upOut, framing.length)
                upOut.flush()
            }
            HttpRequestBodyFraming.Chunked -> {
                forwardChunkedRequestBody(inp, upOut)
                upOut.flush()
            }
        }

        val bufUpIn = if (upIn is BufferedInputStream) upIn else BufferedInputStream(upIn, 16384)
        var finalStatus = 0
        var interimCount = 0
        while (isRunning()) {
            val respLines = readResponseHeaderLines(bufUpIn, isRunning, idleTimeoutMs)
                ?: throw EOFException("Upstream closed before sending HTTP response headers")
            val statusLine = respLines[0]
            val code = parseResponseStatusCode(statusLine)
            if (code in 100..199 && code != 101) {
                if (++interimCount > MAX_INTERIM_RESPONSES) throw IOException("Too many 1xx interim responses")
                val interim = buildString {
                    for (line in respLines) append(line).append("\r\n")
                    append("\r\n")
                }
                out.write(interim.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                continue
            }
            finalStatus = code
            out.write(rebuildResponseHead(statusLine, respLines.subList(1, respLines.size)).toByteArray(Charsets.ISO_8859_1))
            out.flush()
            break
        }
        if (req.method == "HEAD" || finalStatus == 204 || finalStatus == 304) return true

        val buf = ByteArray(16384)
        var lastActivityMs = System.currentTimeMillis()
        while (isRunning()) {
            val n = try {
                bufUpIn.read(buf)
            } catch (_: SocketTimeoutException) {
                if (System.currentTimeMillis() - lastActivityMs >= idleTimeoutMs) break
                continue
            }
            if (n <= 0) break
            lastActivityMs = System.currentTimeMillis()
            out.write(buf, 0, n)
            out.flush()
        }
        out.flush()
        return true
    }

    private fun copyExactBytes(inp: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(16384)
        var remaining = length
        while (remaining > 0L) {
            val n = inp.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("Unexpected EOF while reading HTTP request body")
            if (n > 0) {
                out.write(buf, 0, n)
                remaining -= n.toLong()
            }
        }
    }

    private fun readStrictCrlfLine(inp: InputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream(64)
        var count = 0
        while (count < maxBytes) {
            val b = inp.read()
            if (b < 0 || b == 0 || b == '\n'.code) return null
            count++
            if (b == '\r'.code) {
                return if (inp.read() == '\n'.code) buf.toString(Charsets.ISO_8859_1.name()) else null
            }
            buf.write(b)
        }
        return null
    }

    private fun forwardChunkedRequestBody(inp: InputStream, upOut: OutputStream) {
        val crlf = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        while (true) {
            val sizeLine = readStrictCrlfLine(inp, MAX_CHUNK_LINE_BYTES)
                ?: throw IOException("Malformed HTTP chunk-size line")
            val hexPart = sizeLine.substringBefore(';').trim()
            if (hexPart.isEmpty() || hexPart.length > 15 || !hexPart.all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
                }
            ) throw IOException("Invalid HTTP chunk size '$hexPart'")
            val chunkSize = hexPart.toLong(16)
            upOut.write(sizeLine.toByteArray(Charsets.ISO_8859_1))
            upOut.write(crlf)
            if (chunkSize == 0L) {
                var trailerCount = 0
                while (true) {
                    val trailer = readStrictCrlfLine(inp, MAX_CHUNK_LINE_BYTES)
                        ?: throw EOFException("Unexpected EOF in HTTP chunked trailer")
                    if (trailer.isEmpty()) {
                        upOut.write(crlf)
                        return
                    }
                    if (++trailerCount > MAX_HEADER_LINES) throw IOException("Excessive HTTP chunked trailers")
                    val colon = trailer.indexOf(':')
                    if (colon <= 0 || !isValidHttpToken(trailer.substring(0, colon))) {
                        throw IOException("Malformed HTTP chunked trailer")
                    }
                    val name = trailer.substring(0, colon)
                    if (!name.equals("Proxy-Authorization", ignoreCase = true) &&
                        !name.equals("Proxy-Connection", ignoreCase = true)
                    ) {
                        upOut.write(trailer.toByteArray(Charsets.ISO_8859_1))
                        upOut.write(crlf)
                    }
                }
            }
            copyExactBytes(inp, upOut, chunkSize)
            if (inp.read() != '\r'.code || inp.read() != '\n'.code) {
                throw IOException("Missing CRLF terminator after HTTP chunk payload")
            }
            upOut.write(crlf)
        }
    }

    private fun readResponseHeaderLines(
        inp: InputStream,
        isRunning: () -> Boolean,
        idleTimeoutMs: Long,
    ): List<String>? {
        val lines = ArrayList<String>(16)
        val lineBuf = ByteArrayOutputStream(256)
        var totalBytes = 0
        var lastActivityMs = System.currentTimeMillis()
        while (totalBytes < MAX_HEADER_BYTES && isRunning()) {
            val b = try {
                inp.read()
            } catch (_: SocketTimeoutException) {
                if (System.currentTimeMillis() - lastActivityMs >= idleTimeoutMs) return null
                continue
            }
            if (b < 0) return null
            lastActivityMs = System.currentTimeMillis()
            totalBytes++
            if (b == '\r'.code) continue
            if (b == '\n'.code) {
                if (lineBuf.size() == 0) return if (lines.isEmpty()) null else lines
                if (lines.size >= MAX_HEADER_LINES) return null
                lines.add(lineBuf.toString(Charsets.ISO_8859_1.name()))
                lineBuf.reset()
            } else {
                lineBuf.write(b)
            }
        }
        return null
    }

    private fun parseResponseStatusCode(statusLine: String): Int {
        val parts = statusLine.trim().split(' ')
        return if (parts.size >= 2 && parts[0].startsWith("HTTP/1.", ignoreCase = true)) {
            parts[1].toIntOrNull() ?: 0
        } else 0
    }
}
