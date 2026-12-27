package com.aegisbox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Unprivileged App-UID Local VPN Proxy (HTTP CONNECT + HTTP Forward + SOCKS5 RFC 1928/1929).
 *
 * Why:
 * - On Android (including RedMagic 8S Pro with active `tun0`), `netd` routes `VpnService` traffic
 *   via `ip rule uidrange 10000-19999 lookup tun0`. Container processes (`UID 60000+` / `UID 0`)
 *   bypass or are blocked by lock-down VPNs.
 * - Running outbound connections from the unprivileged Android App process (`UID 10xxx`) routes
 *   seamlessly through the active Android `VpnService` with ZERO host `iptables` mutations!
 *
 * Security Invariants:
 * 1. Binds strictly to `127.0.0.1:<ephemeral_port>` (never `0.0.0.0`).
 * 2. Mandatory per-session 128-bit random password authentication (constant-time comparison) on
 *    BOTH HTTP (`Proxy-Authorization: Basic`) and SOCKS5 (RFC 1929 method `0x02` ONLY).
 * 3. Strict RFC 9112 §5.1 HTTP header parsing (rejects bare LF/CR, obs-fold, whitespace before `:`,
 *    invalid version/scheme) and unified parsed-name stripping of `Proxy-Authorization` & hop-by-hop headers.
 * 4. Anti-SSRF destination validation AFTER DNS resolution via `activeNetwork.getAllByName()`:
 *    blocks loopback (`127.0.0.0/8`, `::1`), unspecified (`0.0.0.0`, `::`), link-local
 *    (`169.254.0.0/16`, `fe80::/10`), multicast/broadcast (`224.0.0.0/4`, `255.255.255.255`,
 *    `::ffff:224.0.0.0/100`), AND all local device `NetworkInterface` IPs (e.g. `wlan0:5555`).
 * 5. Bounded concurrency (max 64 simultaneous tunnels), idle tunnel timeout, and tracked socket
 *    teardown on `stop()` so `tunnelSlots` can never leak or deadlock.
 */
class AegisVpnProxy(
    private val context: Context,
    private val tokenManager: KeystoreTokenManager? = null,
) {
    companion object {
        private const val PROXY_USER = "aegis"
        private const val MAX_CONCURRENT_TUNNELS = 64
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_HEADER_LINES = 128
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val TUNNEL_POLL_TIMEOUT_MS = 30_000
        private const val TUNNEL_IDLE_TIMEOUT_MS = 120_000L
        private const val LOCAL_IFACE_CACHE_MS = 2_000L

        private fun isValidHttpToken(s: String): Boolean {
            if (s.isEmpty()) return false
            for (ch in s) {
                val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') ||
                    ch in "!#$%&'*+-.^_`|~"
                if (!ok) return false
            }
            return true
        }
    }

    private val running = AtomicBoolean(false)
    private val acceptExec = Executors.newSingleThreadExecutor()
    private val workerExec = Executors.newCachedThreadPool()
    private val tunnelSlots = Semaphore(MAX_CONCURRENT_TUNNELS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var localIfaceCacheTimeMs: Long = 0L

    @Volatile
    private var localIfaceIps: Set<ByteArrayKey> = emptySet()

    private class ByteArrayKey(val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is ByteArrayKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var boundPort: Int = 0
        private set

    @Volatile
    var sessionPassword: String = ""
        private set

    @Synchronized
    fun start(): Int {
        if (running.get() && boundPort > 0 && serverSocket?.isClosed == false) return boundPort
        // Derive a stable per-install 128-bit password from Android Keystore when available so
        // surviving isolated_net_ns OCI containers seamlessly keep proxy auth across App restarts!
        sessionPassword = if (tokenManager != null) {
            val base = tokenManager.getOrCreateToken()
            MessageDigest.getInstance("SHA-256")
                .digest("$base:vpn_proxy".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(32)
        } else {
            val rnd = ByteArray(16)
            SecureRandom().nextBytes(rnd)
            rnd.joinToString("") { "%02x".format(it) }
        }

        // Explicitly bind IPv4 127.0.0.1 (InetAddress.getLoopbackAddress() returns IPv6 ::1 on Android 13+ ART!)
        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val ss = ServerSocket(0, 64, ipv4Loopback)
        serverSocket = ss
        boundPort = ss.localPort
        running.set(true)

        acceptExec.execute { acceptLoop(ss) }
        return boundPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        boundPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
        // Close every active client & upstream socket to immediately unblock blocking SocketInputStream.read()
        // and release all tunnelSlots cleanly!
        for (sock in activeSockets.toList()) {
            activeSockets.remove(sock)
            runCatching { sock.close() }
        }
    }

    fun isAndroidVpnActive(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    fun httpProxyUrl(): String =
        if (boundPort > 0 && sessionPassword.isNotEmpty()) {
            "http://$PROXY_USER:$sessionPassword@127.0.0.1:$boundPort"
        } else ""

    fun socks5ProxyUrl(): String =
        if (boundPort > 0 && sessionPassword.isNotEmpty()) {
            "socks5h://$PROXY_USER:$sessionPassword@127.0.0.1:$boundPort"
        } else ""

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            if (!running.get() || !tunnelSlots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            activeSockets.add(client)
            workerExec.execute {
                try {
                    client.tcpNoDelay = true
                    client.soTimeout = 15_000
                    handleClient(client)
                } catch (_: Exception) {
                    // Closed / timed out / invalid protocol
                } finally {
                    activeSockets.remove(client)
                    runCatching { client.close() }
                    tunnelSlots.release()
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        val inp = BufferedInputStream(client.getInputStream(), 8192)
        val out = client.getOutputStream()
        inp.mark(1)
        val first = inp.read()
        if (first < 0) return
        inp.reset()

        if (first == 0x05) {
            handleSocks5(client, inp, out)
        } else {
            handleHttp(client, inp, out)
        }
    }

    private fun checkCredentials(user: String, pass: String): Boolean {
        val expectedPass = sessionPassword
        if (expectedPass.isEmpty()) return false
        val uOk = MessageDigest.isEqual(
            user.toByteArray(Charsets.UTF_8),
            PROXY_USER.toByteArray(Charsets.UTF_8)
        )
        val pOk = MessageDigest.isEqual(
            pass.toByteArray(Charsets.UTF_8),
            expectedPass.toByteArray(Charsets.UTF_8)
        )
        return uOk && pOk
    }

    private fun currentLocalInterfaceIps(): Set<ByteArrayKey> {
        val now = System.currentTimeMillis()
        if (now - localIfaceCacheTimeMs < LOCAL_IFACE_CACHE_MS) {
            return localIfaceIps
        }
        val set = HashSet<ByteArrayKey>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    set.add(ByteArrayKey(addrs.nextElement().address))
                }
            }
        }
        localIfaceIps = set
        localIfaceCacheTimeMs = now
        return set
    }

    private fun isDisallowedIPv4(b0: Int, b1: Int, b2: Int, b3: Int): Boolean {
        if (b0 == 127 || b0 == 0) return true
        if (b0 == 169 && b1 == 254) return true
        if ((b0 and 0xF0) == 0xE0) return true // 224.0.0.0/4 multicast
        if (b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255) return true // limited broadcast
        return false
    }

    private fun isDisallowedTarget(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return true
        }
        val b = addr.address
        val localIps = currentLocalInterfaceIps()
        if (localIps.contains(ByteArrayKey(b))) return true

        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            if (isDisallowedIPv4(b0, b1, b2, b3)) return true
        } else if (b.size == 16) {
            // Check IPv4-mapped IPv6 (::ffff:a.b.c.d)
            var v4Mapped = true
            for (i in 0 until 10) if (b[i].toInt() != 0) { v4Mapped = false; break }
            if (v4Mapped && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF) {
                val b0 = b[12].toInt() and 0xFF
                val b1 = b[13].toInt() and 0xFF
                val b2 = b[14].toInt() and 0xFF
                val b3 = b[15].toInt() and 0xFF
                if (isDisallowedIPv4(b0, b1, b2, b3)) return true
                val v4Only = byteArrayOf(b[12], b[13], b[14], b[15])
                if (localIps.contains(ByteArrayKey(v4Only))) return true
            }
        }
        return false
    }

    /**
     * Resolve target via Android's activeNetwork, verify anti-SSRF rules on ALL returned IPs,
     * and open a connected outbound socket bound to the active Android network (App-UID VPN routed).
     */
    private fun dialExternal(host: String, port: Int): Socket {
        if (!running.get()) throw IOException("Proxy stopped")
        if (port !in 1..65535) throw SecurityException("Invalid port $port")
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        if (cleanHost.isEmpty()) throw SecurityException("Empty host")

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val activeNet: Network? = cm?.activeNetwork
        val addrs: Array<InetAddress> = try {
            activeNet?.getAllByName(cleanHost) ?: InetAddress.getAllByName(cleanHost)
        } catch (e: Exception) {
            InetAddress.getAllByName(cleanHost)
        }
        if (addrs.isEmpty()) throw IOException("Unresolvable host: $cleanHost")

        // Reject if ANY resolved address is loopback / link-local / unspecified / broadcast / local NIC
        for (a in addrs) {
            if (isDisallowedTarget(a)) {
                throw SecurityException("SSRF blocked: destination $cleanHost resolved to disallowed address ${a.hostAddress}")
            }
        }

        // Prefer IPv4 first if available, else first address
        val ordered = addrs.sortedBy { if (it is Inet4Address) 0 else 1 }
        var lastErr: Exception? = null
        for (target in ordered) {
            val sock = Socket()
            try {
                if (activeNet != null) {
                    runCatching { activeNet.bindSocket(sock) }
                }
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(target, port), CONNECT_TIMEOUT_MS)
                activeSockets.add(sock)
                if (!running.get()) {
                    activeSockets.remove(sock)
                    runCatching { sock.close() }
                    throw IOException("Proxy stopped during connect")
                }
                return sock
            } catch (e: Exception) {
                activeSockets.remove(sock)
                runCatching { sock.close() }
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Connect failed to $cleanHost:$port")
    }

    /* ========================================================================
     * HTTP Proxy (CONNECT tunneling + plain HTTP absolute-URI forwarding)
     * Strict RFC 9112 §5.1 framing & unified parsed-header auth/stripping
     * ======================================================================== */
    private fun handleHttp(client: Socket, inp: InputStream, out: OutputStream) {
        val lines = readStrictHttpHeaderLines(inp) ?: run {
            sendHttpStatus(out, "400 Bad Request")
            return
        }
        if (lines.isEmpty()) {
            sendHttpStatus(out, "400 Bad Request")
            return
        }

        val reqParts = lines[0].split(" ")
        if (reqParts.size != 3) {
            sendHttpStatus(out, "400 Bad Request")
            return
        }
        val method = reqParts[0].uppercase()
        val target = reqParts[1]
        val version = reqParts[2]
        if (!isValidHttpToken(method) || target.isEmpty() || (version != "HTTP/1.0" && version != "HTTP/1.1")) {
            sendHttpStatus(out, "400 Bad Request")
            return
        }

        // Parse EVERY header line strictly per RFC 9112 §5.1:
        // - Reject obs-fold (leading whitespace)
        // - Reject any whitespace before ':' or non-token header field name (prevents "Proxy-Authorization :" leak!)
        val parsedHeaders = ArrayList<Pair<String, String>>(lines.size)
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) {
                sendHttpStatus(out, "400 Bad Request")
                return
            }
            val rawName = line.substring(0, colon)
            if (!isValidHttpToken(rawName)) {
                sendHttpStatus(out, "400 Bad Request")
                return
            }
            val value = line.substring(colon + 1).trim()
            parsedHeaders.add(rawName to value)
        }

        // Verify mandatory Proxy-Authorization: Basic <base64> using the exact parsed header list
        var authOk = false
        for ((name, valStr) in parsedHeaders) {
            if (name.equals("Proxy-Authorization", ignoreCase = true)) {
                if (valStr.startsWith("Basic ", ignoreCase = true)) {
                    val decoded = runCatching {
                        String(Base64.decode(valStr.substring(6).trim(), Base64.DEFAULT), Charsets.UTF_8)
                    }.getOrNull()
                    if (decoded != null) {
                        val sep = decoded.indexOf(':')
                        if (sep > 0) {
                            authOk = checkCredentials(decoded.substring(0, sep), decoded.substring(sep + 1))
                        }
                    }
                }
            }
        }
        if (!authOk) {
            out.write(
                ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                    "Proxy-Authenticate: Basic realm=\"AegisBox\"\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            )
            out.flush()
            return
        }

        if (method == "CONNECT") {
            val (host, port) = parseHostPort(target, 443) ?: run {
                sendHttpStatus(out, "400 Bad Request")
                return
            }
            val upstream = try {
                dialExternal(host, port)
            } catch (e: SecurityException) {
                sendHttpStatus(out, "403 Forbidden")
                return
            } catch (e: Exception) {
                sendHttpStatus(out, "502 Bad Gateway")
                return
            }
            try {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                relayBidirectional(client, inp, out, upstream)
            } finally {
                activeSockets.remove(upstream)
                runCatching { upstream.close() }
            }
        } else {
            // Standard HTTP request forwarding (e.g., `GET http://dl-cdn.alpinelinux.org/... HTTP/1.1`)
            val uri = runCatching { URI(target) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host
            if (scheme != "http" || host.isNullOrBlank() || uri.rawUserInfo != null) {
                sendHttpStatus(out, "400 Bad Request")
                return
            }
            val port = if (uri.port > 0) uri.port else 80
            val path = buildString {
                append(uri.rawPath.takeIf { !it.isNullOrEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) append("?").append(uri.rawQuery)
            }
            val upstream = try {
                dialExternal(host, port)
            } catch (e: SecurityException) {
                sendHttpStatus(out, "403 Forbidden")
                return
            } catch (e: Exception) {
                sendHttpStatus(out, "502 Bad Gateway")
                return
            }
            try {
                // Collect hop-by-hop headers named by any Connection header (RFC 9110 §7.6.1)
                val stripNames = HashSet<String>().apply {
                    add("proxy-authorization")
                    add("proxy-authenticate")
                    add("proxy-connection")
                    add("connection")
                    add("keep-alive")
                    add("upgrade")
                }
                for ((name, value) in parsedHeaders) {
                    if (name.equals("Connection", ignoreCase = true)) {
                        for (tok in value.split(',')) {
                            val t = tok.trim().lowercase()
                            if (t.isNotEmpty() && t != "content-length" && t != "transfer-encoding") {
                                stripNames.add(t)
                            }
                        }
                    }
                }

                val upOut = upstream.getOutputStream()
                val rebuilt = StringBuilder()
                rebuilt.append("$method $path $version\r\n")
                for ((name, value) in parsedHeaders) {
                    if (stripNames.contains(name.lowercase())) continue
                    rebuilt.append(name).append(": ").append(value).append("\r\n")
                }
                rebuilt.append("Connection: close\r\n\r\n")
                upOut.write(rebuilt.toString().toByteArray(Charsets.ISO_8859_1))
                upOut.flush()
                client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                relayBidirectional(client, inp, out, upstream)
            } finally {
                activeSockets.remove(upstream)
                runCatching { upstream.close() }
            }
        }
    }

    /**
     * Strictly read CRLF-terminated HTTP start-line and header lines (RFC 9112 §2.2 & §5.1).
     * Rejects ANY bare `\n`, bare `\r`, NUL byte, oversized header block, or excessive line count.
     */
    private fun readStrictHttpHeaderLines(inp: InputStream): List<String>? {
        val lines = ArrayList<String>(16)
        val lineBuf = ByteArrayOutputStream(256)
        var totalBytes = 0
        while (totalBytes < MAX_HEADER_BYTES) {
            val b = inp.read()
            if (b < 0) return null
            totalBytes++
            if (b == 0 || b == '\n'.code) {
                // Bare LF or NUL byte -> reject smuggling!
                return null
            }
            if (b == '\r'.code) {
                val next = inp.read()
                if (next != '\n'.code) {
                    // Bare CR without LF -> reject smuggling!
                    return null
                }
                totalBytes++
                if (lineBuf.size() == 0) {
                    return if (lines.isEmpty()) null else lines
                }
                if (lines.size >= MAX_HEADER_LINES) return null
                lines.add(lineBuf.toString(Charsets.ISO_8859_1.name()))
                lineBuf.reset()
            } else {
                lineBuf.write(b)
            }
        }
        return null
    }

    private fun sendHttpStatus(out: OutputStream, status: String) {
        runCatching {
            out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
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
        val host = s.substring(0, colon)
        val port = s.substring(colon + 1).toIntOrNull() ?: return null
        return host to port
    }

    /* ========================================================================
     * SOCKS5 Proxy (RFC 1928 + mandatory RFC 1929 Username/Password Auth)
     * ======================================================================== */
    private fun handleSocks5(client: Socket, inp: InputStream, out: OutputStream) {
        val ver = inp.read()
        val nMethods = inp.read()
        if (ver != 0x05 || nMethods <= 0) return
        val methods = readExact(inp, nMethods)
        if (!methods.contains(0x02.toByte())) {
            out.write(byteArrayOf(0x05, 0xFF.toByte()))
            out.flush()
            return
        }
        // Require RFC 1929 Username/Password auth (never 0x00 No-Auth!)
        out.write(byteArrayOf(0x05, 0x02))
        out.flush()

        val authVer = inp.read()
        val uLen = inp.read()
        if (authVer != 0x01 || uLen !in 1..255) return
        val user = String(readExact(inp, uLen), Charsets.UTF_8)
        val pLen = inp.read()
        if (pLen !in 1..255) return
        val pass = String(readExact(inp, pLen), Charsets.UTF_8)

        if (!checkCredentials(user, pass)) {
            out.write(byteArrayOf(0x01, 0x01))
            out.flush()
            return
        }
        out.write(byteArrayOf(0x01, 0x00))
        out.flush()

        val hdr = readExact(inp, 4)
        if (hdr[0].toInt() != 0x05 || hdr[1].toInt() != 0x01) {
            // Only CONNECT (0x01) supported
            sendSocks5Reply(out, 0x07)
            return
        }
        val host = when (hdr[3].toInt() and 0xFF) {
            0x01 -> InetAddress.getByAddress(readExact(inp, 4)).hostAddress ?: return
            0x03 -> {
                val len = inp.read()
                if (len !in 1..255) return
                String(readExact(inp, len), Charsets.UTF_8)
            }
            0x04 -> InetAddress.getByAddress(readExact(inp, 16)).hostAddress ?: return
            else -> {
                sendSocks5Reply(out, 0x08)
                return
            }
        }
        val portBytes = readExact(inp, 2)
        val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

        val upstream = try {
            dialExternal(host, port)
        } catch (e: SecurityException) {
            sendSocks5Reply(out, 0x02) // Connection not allowed by ruleset (SSRF blocked)
            return
        } catch (e: Exception) {
            sendSocks5Reply(out, 0x05) // Connection refused / unreachable
            return
        }
        try {
            sendSocks5Reply(out, 0x00)
            client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
            upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
            relayBidirectional(client, inp, out, upstream)
        } finally {
            activeSockets.remove(upstream)
            runCatching { upstream.close() }
        }
    }

    private fun sendSocks5Reply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun readExact(inp: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) throw EOFException("Unexpected EOF")
            off += r
        }
        return buf
    }

    private fun relayBidirectional(
        clientSock: Socket,
        cIn: InputStream,
        cOut: OutputStream,
        upSock: Socket,
    ) {
        val uIn = upSock.getInputStream()
        val uOut = upSock.getOutputStream()
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val f = workerExec.submit {
            val buf = ByteArray(16384)
            try {
                while (running.get()) {
                    val n = try {
                        cIn.read(buf)
                    } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActivityMs.get() >= TUNNEL_IDLE_TIMEOUT_MS) break
                        continue
                    }
                    if (n <= 0) break
                    lastActivityMs.set(System.currentTimeMillis())
                    uOut.write(buf, 0, n)
                    uOut.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { upSock.shutdownOutput() }
            }
        }
        val buf = ByteArray(16384)
        try {
            while (running.get()) {
                val n = try {
                    uIn.read(buf)
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivityMs.get() >= TUNNEL_IDLE_TIMEOUT_MS) break
                    continue
                }
                if (n <= 0) break
                lastActivityMs.set(System.currentTimeMillis())
                cOut.write(buf, 0, n)
                cOut.flush()
            }
        } catch (_: Exception) {
        } finally {
            // Closing clientSock & upSock unblocks the peer pump thread cleanly!
            runCatching { clientSock.shutdownInput() }
            runCatching { upSock.close() }
            runCatching { f.cancel(true) }
        }
    }
}
