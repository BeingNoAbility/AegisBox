package com.aegisbox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * M5a (v1.2a): Unprivileged App-UID Reverse-Connect `AF_UNIX` Raw TCP/UDP Outbound Relay.
 *
 * Replaces any insecure loopback RFC 1928 `UDP ASSOCIATE` socket:
 * 1. Binds strictly at `<app_cache>/run/net_relay.sock` (mode `0600` inside App-owned `0700` dir).
 * 2. Accepts ONLY root daemon (`SO_PEERCRED == 0`) + mutual constant-time 256-bit Keystore token auth.
 * 3. Enforces anti-SSRF on raw destination IPv4 (blocks `0.0.0.0/8`, `127.0.0.0/8`, `169.254.0.0/16`,
 *    `224.0.0.0/4`, `240.0.0.0/4`, `10.88.0.0/24`, AND all live Android `NetworkInterface` IPs!).
 * 4. Enforces fair concurrency quotas: global cap `128`, per-container `instId` cap `64`.
 * 5. Binds outbound `Socket` / `DatagramSocket` to `ConnectivityManager.activeNetwork` so Android's
 *    `VpnService` (`tun0` `uidrange 10xxx`) routes raw container TCP/UDP seamlessly with ZERO host `iptables`!
 */
class AegisNetRelay(
    private val context: Context,
    private val vault: VaultManager,
    private val tokenManager: KeystoreTokenManager,
) {
    companion object {
        const val OP_TCP_OPEN: Byte = 0x01
        const val OP_UDP_SESSION: Byte = 0x02

        const val STATUS_OK: Byte = 0x00
        const val STATUS_SSRF_BLOCKED: Byte = 0x01
        const val STATUS_QUOTA_EXCEEDED: Byte = 0x02
        const val STATUS_CONNECT_ERR: Byte = 0x03

        private const val GLOBAL_MAX_TUNNELS = 128
        private const val PER_CONTAINER_MAX_TUNNELS = 64
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val TCP_POLL_TIMEOUT_MS = 20_000
        private const val TCP_IDLE_TIMEOUT_MS = 120_000L
        private const val UDP_IDLE_TIMEOUT_MS = 60_000L
        private const val LOCAL_IFACE_CACHE_MS = 2_000L
    }

    private val running = AtomicBoolean(false)
    private val acceptExec = Executors.newSingleThreadExecutor()
    private val workerExec = Executors.newCachedThreadPool()
    private val globalSlots = Semaphore(GLOBAL_MAX_TUNNELS)
    private val perContainerCounts = ConcurrentHashMap<Int, Int>()
    private val activeClients = ConcurrentHashMap.newKeySet<UnixClientSocket>()
    private val activeTcpSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUdpSockets = ConcurrentHashMap.newKeySet<DatagramSocket>()

    @Volatile
    private var serverSocket: UnixServerSocket? = null

    @Volatile
    var sockPath: String = ""
        private set

    @Volatile
    var relayToken: String = ""
        private set

    @Volatile
    private var localIfaceCacheMs: Long = 0L

    @Volatile
    private var localIfaceIpv4s: Set<Int> = emptySet()

    @Synchronized
    fun start(): Pair<String, String> {
        if (running.get() && serverSocket != null && sockPath.isNotEmpty() && relayToken.isNotEmpty()) {
            return sockPath to relayToken
        }
        val base = tokenManager.getOrCreateToken()
        val derived = MessageDigest.getInstance("SHA-256")
            .digest("$base:net_relay_v1".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) } // exact 64 hex ASCII bytes

        val runDir = vault.runRoot
        runDir.mkdirs()
        runCatching { Os.chmod(runDir.absolutePath, 0b111_000_000 /* 0700 */) }
        val file = File(runDir, "net_relay.sock")
        if (file.exists()) file.delete()

        val ss = UnixServerSocket(file.absolutePath, 0b110_000_000 /* 0600 */)
        serverSocket = ss
        sockPath = file.absolutePath
        relayToken = derived
        running.set(true)

        acceptExec.execute { acceptLoop(ss, derived.toByteArray(Charsets.US_ASCII)) }
        return sockPath to relayToken
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in activeClients.toList()) {
            activeClients.remove(c)
            runCatching { c.close() }
        }
        for (s in activeTcpSockets.toList()) {
            activeTcpSockets.remove(s)
            runCatching { s.close() }
        }
        for (u in activeUdpSockets.toList()) {
            activeUdpSockets.remove(u)
            runCatching { u.close() }
        }
    }

    private fun acceptLoop(ss: UnixServerSocket, expectedToken: ByteArray) {
        try {
            while (running.get()) {
                val client = try {
                    // Strictly accept ONLY root aegisd (`SO_PEERCRED == 0`)!
                    ss.accept(expectedPeerUid = 0)
                } catch (e: Exception) {
                    if (!running.get()) break
                    val msg = e.message.orEmpty()
                    val isFatalClosed = !msg.contains("SO_PEERCRED") && (
                        msg.contains("invalid server fd") ||
                            msg.contains("errno=9:") ||
                            msg.contains("errno=22:") ||
                            msg.contains("errno=88:")
                        )
                    if (isFatalClosed) break
                    // SO_PEERCRED rejection or transient accept4 errors (EINTR/EAGAIN/ECONNABORTED/EMFILE)
                    // MUST NOT permanently kill the relay accept loop!
                    if (msg.contains("errno=24:") || msg.contains("errno=23:")) {
                        runCatching { Thread.sleep(20L) }
                    }
                    continue
                }
                if (!running.get() || !globalSlots.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                activeClients.add(client)
                workerExec.execute {
                    try {
                        handleRelayClient(client, expectedToken)
                    } catch (_: Exception) {
                        // Disconnected / invalid auth / closed
                    } finally {
                        activeClients.remove(client)
                        runCatching { client.close() }
                        globalSlots.release()
                    }
                }
            }
        } finally {
            synchronized(this) {
                if (serverSocket === ss) {
                    running.set(false)
                    runCatching { ss.close() }
                    serverSocket = null
                }
            }
        }
    }

    private fun tryAcquireContainerSlot(instId: Int): Boolean {
        var acquired = false
        perContainerCounts.compute(instId) { _, cur ->
            val n = cur ?: 0
            if (n >= PER_CONTAINER_MAX_TUNNELS) {
                acquired = false
                n
            } else {
                acquired = true
                n + 1
            }
        }
        return acquired
    }

    private fun releaseContainerSlot(instId: Int) {
        perContainerCounts.compute(instId) { _, cur ->
            val next = (cur ?: 0) - 1
            if (next <= 0) null else next
        }
    }

    private fun handleRelayClient(client: UnixClientSocket, expectedToken: ByteArray) {
        // Read 64-byte token + 11-byte command header = 75 bytes
        val hdr = ByteArray(75)
        client.readExact(hdr, 0, 75)
        val recvToken = hdr.copyOfRange(0, 64)
        if (!MessageDigest.isEqual(recvToken, expectedToken)) {
            return
        }

        val op = hdr[64]
        val instId = ((hdr[65].toInt() and 0xFF) shl 24) or
            ((hdr[66].toInt() and 0xFF) shl 16) or
            ((hdr[67].toInt() and 0xFF) shl 8) or
            (hdr[68].toInt() and 0xFF)
        val ipBytes = hdr.copyOfRange(69, 73)
        val dstPort = ((hdr[73].toInt() and 0xFF) shl 8) or (hdr[74].toInt() and 0xFF)

        if (!tryAcquireContainerSlot(instId)) {
            sendReply(client, expectedToken, STATUS_QUOTA_EXCEEDED)
            return
        }
        try {
            if (dstPort !in 1..65535 || isDisallowedIpv4(ipBytes)) {
                sendReply(client, expectedToken, STATUS_SSRF_BLOCKED)
                return
            }

            val targetAddr = InetAddress.getByAddress(ipBytes)
            when (op) {
                OP_TCP_OPEN -> serveTcpTunnel(client, expectedToken, targetAddr, dstPort)
                OP_UDP_SESSION -> serveUdpSession(client, expectedToken, targetAddr, dstPort)
                else -> sendReply(client, expectedToken, STATUS_CONNECT_ERR)
            }
        } finally {
            releaseContainerSlot(instId)
        }
    }

    private fun sendReply(client: UnixClientSocket, token: ByteArray, status: Byte) {
        val resp = ByteArray(65)
        System.arraycopy(token, 0, resp, 0, 64)
        resp[64] = status
        client.outputStream.write(resp)
    }

    private fun activeNetwork(): Network? =
        context.getSystemService(ConnectivityManager::class.java)?.activeNetwork

    private fun currentLocalIpv4Ints(): Set<Int> {
        val now = System.currentTimeMillis()
        if (now - localIfaceCacheMs < LOCAL_IFACE_CACHE_MS) {
            return localIfaceIpv4s
        }
        val set = HashSet<Int>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address) {
                        val b = a.address
                        if (b.size == 4) {
                            set.add(ipv4ToInt(b))
                        }
                    }
                }
            }
        }
        localIfaceIpv4s = set
        localIfaceCacheMs = now
        return set
    }

    private fun ipv4ToInt(b: ByteArray): Int =
        ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)

    internal fun isDisallowedIpv4(b: ByteArray): Boolean {
        if (b.size != 4) return true
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        if (b0 == 0 || b0 == 127) return true
        if (b0 == 169 && b1 == 254) return true
        if ((b0 and 0xF0) == 0xE0) return true
        if (b0 >= 240) return true
        if (b0 == 10 && b1 == 88 && b2 == 0) return true
        if (b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255) return true
        if (currentLocalIpv4Ints().contains(ipv4ToInt(b))) return true
        return false
    }

    private fun serveTcpTunnel(
        client: UnixClientSocket,
        token: ByteArray,
        target: InetAddress,
        port: Int,
    ) {
        val upstream = Socket()
        var upToClient: java.util.concurrent.Future<*>? = null
        try {
            try {
                activeNetwork()?.let { net -> runCatching { net.bindSocket(upstream) } }
                upstream.tcpNoDelay = true
                upstream.connect(InetSocketAddress(target, port), CONNECT_TIMEOUT_MS)
                upstream.soTimeout = TCP_POLL_TIMEOUT_MS
                activeTcpSockets.add(upstream)
                if (!running.get()) {
                    runCatching { sendReply(client, token, STATUS_CONNECT_ERR) }
                    return
                }
                sendReply(client, token, STATUS_OK)
            } catch (_: Exception) {
                runCatching { sendReply(client, token, STATUS_CONNECT_ERR) }
                return
            }

            val lastActiveMs = AtomicLong(System.currentTimeMillis())
            val uIn = upstream.getInputStream()
            val uOut = upstream.getOutputStream()
            val cIn = client.inputStream
            val cOut = client.outputStream

            val pumpFuture = workerExec.submit {
                val buf = ByteArray(16384)
                try {
                    while (running.get()) {
                        val n = try {
                            uIn.read(buf)
                        } catch (_: SocketTimeoutException) {
                            if (System.currentTimeMillis() - lastActiveMs.get() >= TCP_IDLE_TIMEOUT_MS) break
                            continue
                        }
                        if (n <= 0) break
                        lastActiveMs.set(System.currentTimeMillis())
                        cOut.write(buf, 0, n)
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { client.close() }
                }
            }
            upToClient = pumpFuture

            var clientEofClean = false
            val buf = ByteArray(16384)
            while (running.get()) {
                val n = cIn.read(buf)
                if (n <= 0) {
                    clientEofClean = true
                    break
                }
                lastActiveMs.set(System.currentTimeMillis())
                uOut.write(buf, 0, n)
                uOut.flush()
            }
            // Honor TCP half-close cleanly: propagate guest FIN to upstream and wait for upstream
            // to finish streaming its full response before closing sockets!
            if (clientEofClean && running.get()) {
                runCatching { upstream.shutdownOutput() }
                runCatching { pumpFuture.get(30L, TimeUnit.SECONDS) }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { upstream.shutdownOutput() }
            activeTcpSockets.remove(upstream)
            runCatching { upstream.close() }
            runCatching { client.close() }
            // Synchronously join child pump thread BEFORE returning so quota slots never release early!
            upToClient?.let { runCatching { it.get(5L, TimeUnit.SECONDS) } }
        }
    }

    private fun serveUdpSession(
        client: UnixClientSocket,
        token: ByteArray,
        target: InetAddress,
        port: Int,
    ) {
        val dgramSock = DatagramSocket()
        val closed = AtomicBoolean(false)
        var rxThread: java.util.concurrent.Future<*>? = null
        try {
            try {
                activeNetwork()?.let { net -> runCatching { net.bindSocket(dgramSock) } }
                dgramSock.connect(InetSocketAddress(target, port))
                dgramSock.soTimeout = 5_000
                activeUdpSockets.add(dgramSock)
                if (!running.get()) {
                    runCatching { sendReply(client, token, STATUS_CONNECT_ERR) }
                    return
                }
                sendReply(client, token, STATUS_OK)
            } catch (_: Exception) {
                runCatching { sendReply(client, token, STATUS_CONNECT_ERR) }
                return
            }

            val lastActiveMs = AtomicLong(System.currentTimeMillis())
            val cOut = client.outputStream

            rxThread = workerExec.submit {
                val rxBuf = ByteArray(65535)
                val pkt = DatagramPacket(rxBuf, rxBuf.size)
                val frameHdr = ByteArray(2)
                try {
                    while (running.get() && !closed.get()) {
                        try {
                            dgramSock.receive(pkt)
                        } catch (_: SocketTimeoutException) {
                            if (System.currentTimeMillis() - lastActiveMs.get() >= UDP_IDLE_TIMEOUT_MS) break
                            continue
                        }
                        val len = pkt.length
                        if (len <= 0 || len > 65507) continue
                        lastActiveMs.set(System.currentTimeMillis())
                        frameHdr[0] = ((len ushr 8) and 0xFF).toByte()
                        frameHdr[1] = (len and 0xFF).toByte()
                        synchronized(cOut) {
                            cOut.write(frameHdr, 0, 2)
                            cOut.write(rxBuf, 0, len)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    closed.set(true)
                    runCatching { client.close() }
                }
            }

            val lenBuf = ByteArray(2)
            while (running.get() && !closed.get()) {
                client.readExact(lenBuf, 0, 2)
                val len = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
                if (len > 65507) throw IOException("UDP frame too large: $len")
                val payload = ByteArray(len)
                if (len > 0) {
                    client.readExact(payload, 0, len)
                }
                lastActiveMs.set(System.currentTimeMillis())
                dgramSock.send(DatagramPacket(payload, len, target, port))
            }
        } catch (_: Exception) {
        } finally {
            closed.set(true)
            activeUdpSockets.remove(dgramSock)
            runCatching { dgramSock.close() }
            runCatching { client.close() }
            // Synchronously join UDP RX thread BEFORE returning so quota slots never release early!
            rxThread?.let { runCatching { it.get(5L, TimeUnit.SECONDS) } }
        }
    }
}
