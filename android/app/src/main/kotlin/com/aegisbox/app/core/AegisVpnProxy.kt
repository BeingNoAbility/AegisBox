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
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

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
 * 3. Anti-SSRF destination validation AFTER DNS resolution via `activeNetwork.getAllByName()`:
 *    blocks loopback (`127.0.0.0/8`, `::1`), unspecified (`0.0.0.0`, `::`), link-local
 *    (`169.254.0.0/16`, `fe80::/10`), and multicast addresses so containers cannot probe
 *    host localhost services (e.g., ADB `5555` or internal App loopback sockets).
 * 4. Bounded concurrency (max 64 simultaneous tunnels) and clean non-blocking shutdown.
 */
class AegisVpnProxy(private val context: Context) {
    companion object {
        private const val PROXY_USER = "aegis"
        private const val MAX_CONCURRENT_TUNNELS = 64
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val CONNECT_TIMEOUT_MS = 10_000
    }

    private val running = AtomicBoolean(false)
    private val acceptExec = Executors.newSingleThreadExecutor()
    private val workerExec = Executors.newCachedThreadPool()
    private val tunnelSlots = Semaphore(MAX_CONCURRENT_TUNNELS)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var boundPort: Int = 0
        private set

    @Volatile
    var sessionPassword: String = ""
        private set

    fun start(): Int {
        if (running.get() && boundPort > 0) return boundPort
        val rnd = ByteArray(16)
        SecureRandom().nextBytes(rnd)
        sessionPassword = rnd.joinToString("") { "%02x".format(it) }

        // Explicitly bind IPv4 127.0.0.1 (InetAddress.getLoopbackAddress() returns IPv6 ::1 on Android 13+ ART!)
        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val ss = ServerSocket(0, 64, ipv4Loopback)
        serverSocket = ss
        boundPort = ss.localPort
        running.set(true)

        acceptExec.execute { acceptLoop(ss) }
        return boundPort
    }

    fun stop() {
        running.set(false)
        boundPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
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
            if (!tunnelSlots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            workerExec.execute {
                try {
                    client.tcpNoDelay = true
                    client.soTimeout = 15_000
                    handleClient(client)
                } catch (_: Exception) {
                    // Closed / timed out / invalid protocol
                } finally {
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

    private fun isDisallowedTarget(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return true
        }
        val b = addr.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if (b0 == 127 || b0 == 0) return true
            if (b0 == 169 && b1 == 254) return true
        } else if (b.size == 16) {
            // Check IPv4-mapped IPv6 (::ffff:a.b.c.d)
            var v4Mapped = true
            for (i in 0 until 10) if (b[i].toInt() != 0) { v4Mapped = false; break }
            if (v4Mapped && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF) {
                val b0 = b[12].toInt() and 0xFF
                val b1 = b[13].toInt() and 0xFF
                if (b0 == 127 || b0 == 0 || (b0 == 169 && b1 == 254)) return true
            }
        }
        return false
    }

    /**
     * Resolve target via Android's activeNetwork, verify anti-SSRF rules on ALL returned IPs,
     * and open a connected outbound socket bound to the active Android network (App-UID VPN routed).
     */
    private fun dialExternal(host: String, port: Int): Socket {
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

        // Reject if ANY resolved address is loopback / link-local / unspecified (anti-DNS-rebinding SSRF)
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
                return sock
            } catch (e: Exception) {
                runCatching { sock.close() }
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Connect failed to $cleanHost:$port")
    }

    /* ========================================================================
     * HTTP Proxy (CONNECT tunneling + plain HTTP absolute-URI forwarding)
     * ======================================================================== */
    private fun handleHttp(client: Socket, inp: InputStream, out: OutputStream) {
        val headerBuf = readHttpHeaders(inp) ?: return
        val headerStr = headerBuf.toString(Charsets.ISO_8859_1)
        val lines = headerStr.split("\r\n")
        if (lines.isEmpty()) return

        val reqParts = lines[0].split(" ")
        if (reqParts.size < 3) {
            sendHttpStatus(out, "400 Bad Request")
            return
        }
        val method = reqParts[0].uppercase()
        val target = reqParts[1]
        val version = reqParts[2]

        // Verify mandatory Proxy-Authorization: Basic <base64>
        var authOk = false
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("Proxy-Authorization", ignoreCase = true)) {
                val valStr = line.substring(idx + 1).trim()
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
            upstream.use { up ->
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                client.soTimeout = 0
                up.soTimeout = 0
                relayBidirectional(inp, out, up.getInputStream(), up.getOutputStream(), up)
            }
        } else {
            // Standard HTTP request forwarding (e.g., `GET http://dl-cdn.alpinelinux.org/... HTTP/1.1`)
            val uri = runCatching { URI(target) }.getOrNull()
            val host = uri?.host
            if (host.isNullOrBlank()) {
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
            upstream.use { up ->
                val upOut = up.getOutputStream()
                val rebuilt = StringBuilder()
                rebuilt.append("$method $path $version\r\n")
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    if (line.isEmpty()) continue
                    val lower = line.lowercase()
                    if (lower.startsWith("proxy-authorization:") || lower.startsWith("proxy-connection:")) continue
                    rebuilt.append(line).append("\r\n")
                }
                rebuilt.append("Connection: close\r\n\r\n")
                upOut.write(rebuilt.toString().toByteArray(Charsets.ISO_8859_1))
                upOut.flush()
                client.soTimeout = 0
                up.soTimeout = 0
                relayBidirectional(inp, out, up.getInputStream(), upOut, up)
            }
        }
    }

    private fun readHttpHeaders(inp: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream(1024)
        var state = 0
        while (baos.size() < MAX_HEADER_BYTES) {
            val b = inp.read()
            if (b < 0) return null
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return baos.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun sendHttpStatus(out: OutputStream, status: String) {
        out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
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
        upstream.use { up ->
            sendSocks5Reply(out, 0x00)
            client.soTimeout = 0
            up.soTimeout = 0
            relayBidirectional(inp, out, up.getInputStream(), up.getOutputStream(), up)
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
        cIn: InputStream,
        cOut: OutputStream,
        uIn: InputStream,
        uOut: OutputStream,
        upSock: Socket,
    ) {
        val f = workerExec.submit {
            val buf = ByteArray(16384)
            try {
                while (true) {
                    val n = cIn.read(buf)
                    if (n <= 0) break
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
            while (true) {
                val n = uIn.read(buf)
                if (n <= 0) break
                cOut.write(buf, 0, n)
                cOut.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { f.cancel(true) }
        }
    }
}
