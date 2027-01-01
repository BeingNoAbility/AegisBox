package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

internal data class BrokerMintRequest(
    val op: Byte,
    val instId: Int,
    val af: Byte,
    val ip: ByteArray,
    val port: Int,
) {
    fun toInetAddress(): InetAddress? = runCatching {
        when (af) {
            AegisNetRelay.AF_INET -> InetAddress.getByAddress(ip.copyOfRange(0, 4))
            AegisNetRelay.AF_INET6 -> InetAddress.getByAddress(ip.copyOfRange(0, 16))
            else -> null
        }
    }.getOrNull()

    override fun equals(other: Any?): Boolean =
        other is BrokerMintRequest && op == other.op && instId == other.instId &&
            af == other.af && port == other.port && ip.contentEquals(other.ip)

    override fun hashCode(): Int =
        (((op * 31 + instId) * 31 + af) * 31 + ip.contentHashCode()) * 31 + port
}

/**
 * v2 Persistent App-Minted Socket FD Broker (`net_relay.sock`) — ZERO JVM data-plane threads or byte copies.
 *
 * 1. Binds `<app_cache>/run/net_relay.sock` (`0600` inside App-owned `0700` dir); accepts ONLY root `aegisd`
 *    (`SO_PEERCRED == 0`) with up to 8 concurrent persistent channels, authenticated once via 64B mutual token.
 * 2. Per-flow 24B request `[op(1) | inst_id(4 BE) | af(1) | ip(16) | port(2 BE)]`:
 *    - `0x01` (`OP_MINT_TCP`): anti-SSRF via [LocalNetworkGuard] (incl. `10.88.0.0/24` & `fd88:ae61::/64`),
 *      mints non-blocking `SOCK_STREAM`, binds `activeNetwork`, initiates non-blocking `Os.connect()`,
 *      hands App-UID FD to `aegisd` via `SCM_RIGHTS` (`ParcelFileDescriptor.dup`).
 *    - `0x02` (`OP_MINT_UDP_EIM`): mints unconnected non-blocking `SOCK_DGRAM` bound to `activeNetwork`
 *      for Endpoint-Independent Mapping in `aegisd`'s `epoll` loop.
 * 3. Every reply is strictly 5 bytes `[status(1) | net_gen(4 BE)]` (+ optional 1 `SCM_RIGHTS` FD).
 */
class AegisNetRelay(
    private val context: Context,
    private val vault: VaultManager,
    private val tokenManager: KeystoreTokenManager,
    private val networkGenerationProvider: () -> Long = { 1L },
) {
    companion object {
        const val OP_MINT_TCP: Byte = 0x01
        const val OP_MINT_UDP_EIM: Byte = 0x02

        const val AF_INET: Byte = 4
        const val AF_INET6: Byte = 6

        const val STATUS_OK: Byte = 0x00
        const val STATUS_SSRF_BLOCKED: Byte = 0x01
        const val STATUS_QUOTA_EXCEEDED: Byte = 0x02
        const val STATUS_CONNECT_ERR: Byte = 0x03

        const val REQ_FRAME_BYTES: Int = 24
        const val REPLY_FRAME_BYTES: Int = 5

        private const val MAX_BROKER_CHANNELS = 64
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val WRITE_TIMEOUT_MS = 5_000

        /** Parse fixed 24-byte broker request `[op(1) | inst_id(4 BE) | af(1) | ip(16) | port(2 BE)]`. */
        internal fun parseBrokerRequest(buf: ByteArray): BrokerMintRequest? {
            if (buf.size != REQ_FRAME_BYTES) return null
            val op = buf[0]
            if (op != OP_MINT_TCP && op != OP_MINT_UDP_EIM) return null
            val instId = ((buf[1].toInt() and 0xFF) shl 24) or
                ((buf[2].toInt() and 0xFF) shl 16) or
                ((buf[3].toInt() and 0xFF) shl 8) or
                (buf[4].toInt() and 0xFF)
            val af = buf[5]
            if (af != AF_INET && af != AF_INET6) return null
            val ip = buf.copyOfRange(6, 22)
            val port = ((buf[22].toInt() and 0xFF) shl 8) or (buf[23].toInt() and 0xFF)
            return BrokerMintRequest(op = op, instId = instId, af = af, ip = ip, port = port)
        }

        /** Encode fixed 5-byte broker reply `[status(1) | net_gen(4 BE)]`. */
        internal fun encodeBrokerReply(status: Byte, netGen: Long): ByteArray {
            val g = (netGen and 0xFFFF_FFFFL).toInt()
            return byteArrayOf(
                status,
                ((g ushr 24) and 0xFF).toByte(),
                ((g ushr 16) and 0xFF).toByte(),
                ((g ushr 8) and 0xFF).toByte(),
                (g and 0xFF).toByte(),
            )
        }

        internal fun isDisallowedBrokerTarget(
            req: BrokerMintRequest,
            checkLocalInterfaces: Boolean = true,
            localIpsOverride: Set<IpBytesKey>? = null,
        ): Boolean {
            if (req.port !in 1..65535) return true
            val addr = req.toInetAddress() ?: return true
            if (req.af == AF_INET6 && addr !is Inet6Address) return true
            return LocalNetworkGuard.isDisallowedAddress(
                addr = addr,
                blockPrivate = false,
                blockAegisTunSubnet = true,
                checkLocalInterfaces = checkLocalInterfaces,
                localIpsOverride = localIpsOverride,
            )
        }
    }

    private val running = AtomicBoolean(false)
    private val acceptExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aegis-net-broker-accept").apply { isDaemon = true }
    }
    private val workerExec = Executors.newCachedThreadPool { r ->
        Thread(r, "aegis-net-broker-ch").apply { isDaemon = true }
    }
    private val channelSlots = Semaphore(MAX_BROKER_CHANNELS)
    private val activeClients = ConcurrentHashMap.newKeySet<UnixClientSocket>()

    @Volatile
    private var serverSocket: UnixServerSocket? = null

    @Volatile
    var sockPath: String = ""
        private set

    @Volatile
    var relayToken: String = ""
        private set

    @Synchronized
    fun start(): Pair<String, String> {
        if (running.get() && serverSocket != null && sockPath.isNotEmpty() && relayToken.isNotEmpty()) {
            return sockPath to relayToken
        }
        val derived = TokenDeriver.deriveNetRelayToken(tokenManager.getOrCreateToken())
        val runDir = vault.runRoot
        runDir.mkdirs()
        try { Os.chmod(runDir.absolutePath, 0b111_000_000 /* 0700 */) } catch (_: Throwable) {}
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
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        for (c in activeClients.toList()) {
            activeClients.remove(c)
            try { c.close() } catch (_: Throwable) {}
        }
    }

    private fun acceptLoop(ss: UnixServerSocket, expectedToken: ByteArray) {
        try {
            while (running.get()) {
                val client = try {
                    ss.accept(expectedPeerUid = 0)
                } catch (e: Exception) {
                    if (!running.get()) break
                    val msg = e.message.orEmpty()
                    val isFatal = !msg.contains("SO_PEERCRED") && (
                        msg.contains("invalid server fd") || msg.contains("errno=9:") ||
                            msg.contains("errno=22:") || msg.contains("errno=88:")
                        )
                    if (isFatal) break
                    if (msg.contains("errno=24:") || msg.contains("errno=23:")) {
                        try { Thread.sleep(20L) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                if (!running.get() || !channelSlots.tryAcquire()) {
                    try { client.close() } catch (_: Throwable) {}
                    continue
                }
                activeClients.add(client)
                workerExec.execute {
                    try {
                        handleBrokerChannel(client, expectedToken)
                    } catch (_: Exception) {
                    } finally {
                        activeClients.remove(client)
                        try { client.close() } catch (_: Throwable) {}
                        channelSlots.release()
                    }
                }
            }
        } finally {
            synchronized(this) {
                if (serverSocket === ss) {
                    running.set(false)
                    try { ss.close() } catch (_: Throwable) {}
                    serverSocket = null
                }
            }
        }
    }

    private fun handleBrokerChannel(client: UnixClientSocket, expectedToken: ByteArray) {
        client.setTimeouts(readTimeoutMs = HANDSHAKE_TIMEOUT_MS, writeTimeoutMs = WRITE_TIMEOUT_MS)
        val recvToken = ByteArray(64)
        client.readExact(recvToken, 0, 64)
        if (!TokenDeriver.constantTimeEquals(recvToken, expectedToken)) return
        client.outputStream.write(expectedToken)
        client.setTimeouts(readTimeoutMs = 0, writeTimeoutMs = WRITE_TIMEOUT_MS)

        val reqBuf = ByteArray(REQ_FRAME_BYTES)
        while (running.get()) {
            client.readExact(reqBuf, 0, REQ_FRAME_BYTES)
            val req = parseBrokerRequest(reqBuf)
            when (req?.op) {
                OP_MINT_TCP -> mintTcpSocket(client, req)
                OP_MINT_UDP_EIM -> mintUdpEimSocket(client, req)
                else -> client.sendWithFd(encodeBrokerReply(STATUS_CONNECT_ERR, currentNetGen()))
            }
        }
    }

    private fun currentNetGen(): Long = networkGenerationProvider()

    private fun activeNetwork(): Network? =
        context.getSystemService(ConnectivityManager::class.java)?.activeNetwork

    private fun sendMintedOrError(client: UnixClientSocket, sockFd: FileDescriptor?) {
        if (sockFd == null) {
            client.sendWithFd(encodeBrokerReply(STATUS_CONNECT_ERR, currentNetGen()))
            return
        }
        try {
            val reply = encodeBrokerReply(STATUS_OK, currentNetGen())
            ParcelFileDescriptor.dup(sockFd).use { pfd -> client.sendWithFd(reply, pfd.fd) }
        } finally {
            try { Os.close(sockFd) } catch (_: Throwable) {}
        }
    }

    private fun mintTcpSocket(client: UnixClientSocket, req: BrokerMintRequest) {
        if (isDisallowedBrokerTarget(req, checkLocalInterfaces = true)) {
            client.sendWithFd(encodeBrokerReply(STATUS_SSRF_BLOCKED, currentNetGen()))
            return
        }
        val targetAddr = req.toInetAddress() ?: run {
            client.sendWithFd(encodeBrokerReply(STATUS_SSRF_BLOCKED, currentNetGen()))
            return
        }
        val domain = if (req.af == AF_INET6) OsConstants.AF_INET6 else OsConstants.AF_INET
        var sockFd: FileDescriptor? = null
        val minted = try {
            val fd = Os.socket(domain, OsConstants.SOCK_STREAM or OsConstants.SOCK_NONBLOCK or OsConstants.SOCK_CLOEXEC, 0)
            sockFd = fd
            activeNetwork()?.let { net -> try { net.bindSocket(fd) } catch (_: Throwable) {} }
            try { Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, 1) } catch (_: Throwable) {}
            if (req.af == AF_INET6) Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_V6ONLY, 1)
            try {
                Os.connect(fd, targetAddr, req.port)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINPROGRESS) throw e
            }
            fd
        } catch (_: Exception) {
            sockFd?.let { try { Os.close(it) } catch (_: Throwable) {} }
            null
        }
        sendMintedOrError(client, minted)
    }

    private fun mintUdpEimSocket(client: UnixClientSocket, req: BrokerMintRequest) {
        val domain = if (req.af == AF_INET6) OsConstants.AF_INET6 else OsConstants.AF_INET
        var sockFd: FileDescriptor? = null
        val minted = try {
            val fd = Os.socket(domain, OsConstants.SOCK_DGRAM or OsConstants.SOCK_NONBLOCK or OsConstants.SOCK_CLOEXEC, 0)
            sockFd = fd
            if (req.af == AF_INET6) Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_V6ONLY, 1)
            activeNetwork()?.let { net -> try { net.bindSocket(fd) } catch (_: Throwable) {} }
            fd
        } catch (_: Exception) {
            sockFd?.let { try { Os.close(it) } catch (_: Throwable) {} }
            null
        }
        sendMintedOrError(client, minted)
    }
}
