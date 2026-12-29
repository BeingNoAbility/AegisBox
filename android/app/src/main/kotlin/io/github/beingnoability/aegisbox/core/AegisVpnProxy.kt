package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class ParsedSocks5Connect(val host: String, val port: Int)

/**
 * Unprivileged App-UID Local VPN Proxy (HTTP CONNECT + Single-Request HTTP Forward + SOCKS5 RFC 1928/1929).
 *
 * Security Invariants:
 * 1. Binds strictly to `127.0.0.1:<ephemeral_port>` (never `0.0.0.0`).
 * 2. Mandatory per-session 128-bit Keystore-derived password authentication (constant-time) on
 *    BOTH HTTP (`Proxy-Authorization: Basic`) and SOCKS5 (RFC 1929 method `0x02` ONLY).
 * 3. Strict RFC 9112 §5.1/§6.3 HTTP header & framing parsing (delegated to [AegisVpnProxyHttp]);
 *    plain-HTTP requests forward strictly Request #1 (zero pipeline leakage, zero early FIN).
 * 4. Anti-SSRF destination validation via [LocalNetworkGuard] AFTER DNS resolution via `activeNetwork`.
 * 5. Bounded concurrency (max 64 simultaneous tunnels), idle tunnel timeout, and tracked socket teardown.
 */
class AegisVpnProxy(
    private val context: Context,
    private val tokenManager: KeystoreTokenManager,
) {
    companion object {
        const val PROXY_USER = "aegis"
        private const val MAX_CONCURRENT_TUNNELS = 64
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val TUNNEL_POLL_TIMEOUT_MS = 30_000
        private const val TUNNEL_IDLE_TIMEOUT_MS = 120_000L

        internal fun isValidHttpToken(s: String): Boolean = AegisVpnProxyHttp.isValidHttpToken(s)
        internal fun readStrictHttpHeaderLines(inp: InputStream): List<String>? = AegisVpnProxyHttp.readStrictHttpHeaderLines(inp)
        internal fun parseStrictHttpRequest(inp: InputStream): ParsedHttpProxyRequest? = AegisVpnProxyHttp.parseStrictHttpRequest(inp)
        internal fun verifyBasicProxyAuth(headers: List<Pair<String, String>>, expectedPass: String): Boolean =
            AegisVpnProxyHttp.verifyBasicProxyAuth(headers, expectedPass)
        internal fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? =
            AegisVpnProxyHttp.parseHostPort(raw, defaultPort)
        internal fun rebuildForwardRequestHead(
            method: String,
            path: String,
            version: String,
            parsedHeaders: List<Pair<String, String>>,
        ): String = AegisVpnProxyHttp.rebuildForwardRequestHead(method, path, version, parsedHeaders)

        internal fun verifyCredentials(user: String, pass: String, expectedPass: String): Boolean =
            expectedPass.isNotEmpty() &&
                TokenDeriver.constantTimeEquals(user, PROXY_USER) &&
                TokenDeriver.constantTimeEquals(pass, expectedPass)

        internal fun readExact(inp: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = inp.read(buf, off, n - off)
                if (r < 0) throw EOFException("Unexpected EOF")
                off += r
            }
            return buf
        }

        /** Perform SOCKS5 RFC 1928/1929 handshake, mandatory `0x02` auth, and CONNECT target parsing. */
        internal fun performSocks5HandshakeAndParseConnect(
            inp: InputStream,
            out: OutputStream,
            expectedPass: String,
        ): ParsedSocks5Connect? {
            val ver = inp.read()
            val nMethods = inp.read()
            if (ver != 0x05 || nMethods <= 0) return null
            if (!readExact(inp, nMethods).contains(0x02.toByte())) {
                out.write(byteArrayOf(0x05, 0xFF.toByte())); out.flush(); return null
            }
            out.write(byteArrayOf(0x05, 0x02)); out.flush()

            val authVer = inp.read()
            val uLen = inp.read()
            if (authVer != 0x01 || uLen !in 1..255) return null
            val user = String(readExact(inp, uLen), Charsets.UTF_8)
            val pLen = inp.read()
            if (pLen !in 1..255) return null
            val pass = String(readExact(inp, pLen), Charsets.UTF_8)
            if (!verifyCredentials(user, pass, expectedPass)) {
                out.write(byteArrayOf(0x01, 0x01)); out.flush(); return null
            }
            out.write(byteArrayOf(0x01, 0x00)); out.flush()

            val hdr = readExact(inp, 4)
            if (hdr[0].toInt() != 0x05 || hdr[1].toInt() != 0x01) {
                sendSocks5Reply(out, 0x07); return null
            }
            val host = when (hdr[3].toInt() and 0xFF) {
                0x01 -> InetAddress.getByAddress(readExact(inp, 4)).hostAddress ?: return null
                0x03 -> {
                    val len = inp.read()
                    if (len !in 1..255) return null
                    String(readExact(inp, len), Charsets.UTF_8)
                }
                0x04 -> InetAddress.getByAddress(readExact(inp, 16)).hostAddress ?: return null
                else -> { sendSocks5Reply(out, 0x08); return null }
            }
            val portBytes = readExact(inp, 2)
            val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            return ParsedSocks5Connect(host, port)
        }

        internal fun sendSocks5Reply(out: OutputStream, rep: Int) {
            out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            out.flush()
        }
    }

    private val running = AtomicBoolean(false)
    private val acceptExec = Executors.newSingleThreadExecutor()
    private val workerExec = Executors.newCachedThreadPool()
    private val tunnelSlots = Semaphore(MAX_CONCURRENT_TUNNELS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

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
        sessionPassword = TokenDeriver.deriveVpnProxyPassword(tokenManager.getOrCreateToken())
        // Explicitly bind IPv4 127.0.0.1 (InetAddress.getLoopbackAddress() returns IPv6 ::1 on Android 13+ ART!)
        val ss = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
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
        closeQuietly(serverSocket)
        serverSocket = null
        for (sock in activeSockets.toList()) {
            activeSockets.remove(sock)
            closeQuietly(sock)
        }
    }

    fun isAndroidVpnActive(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    fun httpProxyUrl(): String =
        if (boundPort > 0 && sessionPassword.isNotEmpty()) {
            "http://$PROXY_USER:$sessionPassword@127.0.0.1:$boundPort"
        } else ""

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try { ss.accept() } catch (_: Exception) { break }
            if (!running.get() || !tunnelSlots.tryAcquire()) {
                closeQuietly(client)
                continue
            }
            activeSockets.add(client)
            workerExec.execute {
                try {
                    client.tcpNoDelay = true
                    client.soTimeout = 15_000
                    handleClient(client)
                } catch (_: Exception) {
                } finally {
                    activeSockets.remove(client)
                    closeQuietly(client)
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
        if (first == 0x05) handleSocks5(client, inp, out) else handleHttp(client, inp, out)
    }

    private fun dialExternal(host: String, port: Int): Socket {
        if (!running.get()) throw IOException("Proxy stopped")
        if (port !in 1..65535) throw SecurityException("Invalid port $port")
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        if (cleanHost.isEmpty()) throw SecurityException("Empty host")

        val activeNet: Network? = context.getSystemService(ConnectivityManager::class.java)?.activeNetwork
        val addrs: Array<InetAddress> = try {
            activeNet?.getAllByName(cleanHost) ?: InetAddress.getAllByName(cleanHost)
        } catch (_: Exception) {
            InetAddress.getAllByName(cleanHost)
        }
        if (addrs.isEmpty()) throw IOException("Unresolvable host: $cleanHost")

        for (a in addrs) {
            if (LocalNetworkGuard.isDisallowedAddress(a, blockPrivate = false, checkLocalInterfaces = true)) {
                throw SecurityException("SSRF blocked: $cleanHost -> ${a.hostAddress}")
            }
        }

        val ordered = addrs.sortedBy { if (it is Inet4Address) 0 else 1 }
        var lastErr: Exception? = null
        for (target in ordered) {
            val sock = Socket()
            try {
                if (activeNet != null) {
                    try { activeNet.bindSocket(sock) } catch (_: Exception) {}
                }
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(target, port), CONNECT_TIMEOUT_MS)
                activeSockets.add(sock)
                if (!running.get()) {
                    activeSockets.remove(sock)
                    closeQuietly(sock)
                    throw IOException("Proxy stopped during connect")
                }
                return sock
            } catch (e: Exception) {
                activeSockets.remove(sock)
                closeQuietly(sock)
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Connect failed to $cleanHost:$port")
    }

    private fun handleHttp(client: Socket, inp: InputStream, out: OutputStream) {
        val req = parseStrictHttpRequest(inp) ?: run {
            AegisVpnProxyHttp.sendHttpStatus(out, "400 Bad Request"); return
        }
        if (!verifyBasicProxyAuth(req.headers, sessionPassword)) {
            out.write(
                ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                    "Proxy-Authenticate: Basic realm=\"AegisBox\"\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            )
            out.flush()
            return
        }

        if (req.method == "CONNECT") {
            val (host, port) = parseHostPort(req.target, 443) ?: run {
                AegisVpnProxyHttp.sendHttpStatus(out, "400 Bad Request"); return
            }
            val upstream = dialForHttpOrRespond(host, port, out) ?: return
            try {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                relayBidirectional(client, inp, out, upstream)
            } finally {
                activeSockets.remove(upstream)
                closeQuietly(upstream)
            }
        } else {
            val uri = runCatching { URI(req.target) }.getOrNull()
            val host = uri?.host
            if (uri?.scheme?.lowercase() != "http" || host.isNullOrBlank() || uri.rawUserInfo != null ||
                AegisVpnProxyHttp.parseRequestBodyFraming(req.headers) == null
            ) {
                AegisVpnProxyHttp.sendHttpStatus(out, "400 Bad Request"); return
            }
            val port = if (uri.port > 0) uri.port else 80
            val path = buildString {
                append(uri.rawPath.takeIf { !it.isNullOrEmpty() } ?: "/")
                if (!uri.rawQuery.isNullOrEmpty()) append("?").append(uri.rawQuery)
            }
            val upstream = dialForHttpOrRespond(host, port, out) ?: return
            try {
                client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
                AegisVpnProxyHttp.forwardSingleHttpRequest(
                    inp, out, upstream, req, path,
                    isRunning = { running.get() },
                    idleTimeoutMs = TUNNEL_IDLE_TIMEOUT_MS,
                )
            } finally {
                activeSockets.remove(upstream)
                closeQuietly(upstream)
            }
        }
    }

    private fun dialForHttpOrRespond(host: String, port: Int, out: OutputStream): Socket? = try {
        dialExternal(host, port)
    } catch (_: SecurityException) {
        AegisVpnProxyHttp.sendHttpStatus(out, "403 Forbidden"); null
    } catch (_: Exception) {
        AegisVpnProxyHttp.sendHttpStatus(out, "502 Bad Gateway"); null
    }

    private fun handleSocks5(client: Socket, inp: InputStream, out: OutputStream) {
        val target = performSocks5HandshakeAndParseConnect(inp, out, sessionPassword) ?: return
        val upstream = try {
            dialExternal(target.host, target.port)
        } catch (_: SecurityException) {
            sendSocks5Reply(out, 0x02); return
        } catch (_: Exception) {
            sendSocks5Reply(out, 0x05); return
        }
        try {
            sendSocks5Reply(out, 0x00)
            client.soTimeout = TUNNEL_POLL_TIMEOUT_MS
            upstream.soTimeout = TUNNEL_POLL_TIMEOUT_MS
            relayBidirectional(client, inp, out, upstream)
        } finally {
            activeSockets.remove(upstream)
            closeQuietly(upstream)
        }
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
                    val n = try { cIn.read(buf) } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActivityMs.get() >= TUNNEL_IDLE_TIMEOUT_MS) break
                        continue
                    }
                    if (n <= 0) break
                    lastActivityMs.set(System.currentTimeMillis())
                    uOut.write(buf, 0, n); uOut.flush()
                }
            } catch (_: Exception) {
            } finally {
                try { upSock.shutdownOutput() } catch (_: Exception) {}
            }
        }
        val buf = ByteArray(16384)
        try {
            while (running.get()) {
                val n = try { uIn.read(buf) } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivityMs.get() >= TUNNEL_IDLE_TIMEOUT_MS) break
                    continue
                }
                if (n <= 0) break
                lastActivityMs.set(System.currentTimeMillis())
                cOut.write(buf, 0, n); cOut.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { clientSock.shutdownInput() } catch (_: Exception) {}
            closeQuietly(upSock)
            f.cancel(true)
        }
    }

    private fun closeQuietly(c: AutoCloseable?) {
        try { c?.close() } catch (_: Exception) {}
    }
}
