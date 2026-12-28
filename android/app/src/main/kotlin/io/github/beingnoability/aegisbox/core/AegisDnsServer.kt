package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.os.CancellationSignal
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unprivileged local DNS backend (`aegis-dnsd`) bound to 127.0.0.1:<ephemeral_port> (UDP + TCP).
 * Uses Android's official DnsResolver.rawQuery() so container DNS automatically follows Wi-Fi <-> 5G,
 * IPv6 464XLAT, Private DNS (DoT), and Android VpnService routing with zero iptables modification.
 * Uses bounded worker threads (anti-thread-exhaustion DoS) and RFC 1035-compliant SERVFAIL responses.
 */
class AegisDnsServer(private val context: Context) {
    companion object {
        /**
         * Parse the first DNS question QNAME from an RFC 1035 query packet (returns `null` if malformed/truncated).
         */
        fun parseQueryName(query: ByteArray): String? {
            if (query.size < 12) return null
            val qdcount = ((query[4].toInt() and 0xFF) shl 8) or (query[5].toInt() and 0xFF)
            if (qdcount < 1) return null
            var pos = 12
            var hops = 0
            val labels = mutableListOf<String>()
            while (true) {
                if (pos >= query.size || hops > 128) return null
                val len = query[pos].toInt() and 0xFF
                if (len == 0) {
                    pos += 1
                    break
                }
                if ((len and 0xC0) != 0) return null
                if (pos + 1 + len > query.size) return null
                labels.add(String(query, pos + 1, len, Charsets.US_ASCII))
                pos += 1 + len
                hops++
            }
            if (pos + 4 > query.size) return null
            return labels.joinToString(".")
        }

        /**
         * Build an RFC 1035 compliant SERVFAIL response preserving the original Question section
         * when valid, or setting QDCOUNT=0 when malformed, with ANCOUNT=NSCOUNT=ARCOUNT=0.
         */
        fun buildServFail(query: ByteArray): ByteArray {
            if (query.size < 12) {
                return ByteArray(12).apply {
                    this[2] = 0x80.toByte()
                    this[3] = (0x80 or 0x02).toByte()
                }
            }
            val qdcount = ((query[4].toInt() and 0xFF) shl 8) or (query[5].toInt() and 0xFF)
            var pos = 12
            var questionsOk = qdcount in 1..4
            if (questionsOk) {
                var q = 0
                while (q < qdcount && questionsOk) {
                    var hops = 0
                    while (true) {
                        if (pos >= query.size || hops > 128) {
                            questionsOk = false
                            break
                        }
                        val len = query[pos].toInt() and 0xFF
                        if (len == 0) {
                            pos += 1
                            break
                        }
                        if ((len and 0xC0) != 0) {
                            questionsOk = false
                            break
                        }
                        pos += 1 + len
                        hops++
                    }
                    if (!questionsOk || pos + 4 > query.size) {
                        questionsOk = false
                        break
                    }
                    pos += 4
                    q++
                }
            }
            val resp = if (questionsOk) query.copyOf(pos) else query.copyOf(12).apply {
                this[4] = 0
                this[5] = 0
            }
            resp[2] = ((query[2].toInt() and 0x01) or 0x80).toByte() // QR=1, preserve RD
            resp[3] = (0x80 or 0x02).toByte() // RA=1, RCODE=SERVFAIL
            for (i in 6 until 12) resp[i] = 0
            return resp
        }
    }

    private val running = AtomicBoolean(false)
    private val listenerExecutor = Executors.newFixedThreadPool(2)
    private val workerExecutor = Executors.newFixedThreadPool(16)
    // Non-blocking inline executor for DnsResolver callbacks so future.complete() NEVER deadlocks workerExecutor!
    private val callbackExecutor = Executor { it.run() }
    private var udpSocket: DatagramSocket? = null
    private var tcpSocket: ServerSocket? = null

    @Volatile
    var boundPort: Int = 0
        private set

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val loopback = InetAddress.getByName("127.0.0.1")
        val udp = DatagramSocket(0, loopback)
        val port = udp.localPort
        udpSocket = udp
        boundPort = port

        // Best-effort matching TCP port for large DNS answers
        tcpSocket = try {
            ServerSocket(port, 16, loopback)
        } catch (_: Exception) {
            null
        }

        listenerExecutor.execute { serveUdp(udp) }
        tcpSocket?.let { tcp -> listenerExecutor.execute { serveTcp(tcp) } }
        return port
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { udpSocket?.close() }
        runCatching { tcpSocket?.close() }
        udpSocket = null
        tcpSocket = null
        boundPort = 0
    }

    private fun serveUdp(socket: DatagramSocket) {
        val buf = ByteArray(4096)
        while (running.get() && !socket.isClosed) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                socket.receive(pkt)
                val query = pkt.data.copyOf(pkt.length)
                val clientAddr = pkt.address
                val clientPort = pkt.port
                workerExecutor.execute {
                    val answer = resolveRaw(query)
                    if (answer != null && !socket.isClosed) {
                        runCatching {
                            socket.send(DatagramPacket(answer, answer.size, clientAddr, clientPort))
                        }
                    }
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun serveTcp(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            try {
                val client: Socket = server.accept()
                workerExecutor.execute {
                    client.use { sock ->
                        sock.soTimeout = 4000
                        val din = DataInputStream(sock.getInputStream())
                        val dout = DataOutputStream(sock.getOutputStream())
                        val qlen = din.readUnsignedShort()
                        if (qlen in 12..65535) {
                            val query = ByteArray(qlen)
                            din.readFully(query)
                            val answer = resolveRaw(query) ?: buildServFail(query)
                            dout.writeShort(answer.size)
                            dout.write(answer)
                            dout.flush()
                        }
                    }
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun resolveRaw(query: ByteArray): ByteArray? {
        if (query.size < 12) return null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val future = CompletableFuture<ByteArray?>()
        val cancel = CancellationSignal()
        try {
            DnsResolver.getInstance().rawQuery(
                network,
                query,
                DnsResolver.FLAG_EMPTY,
                callbackExecutor,
                cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        future.complete(answer)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        future.complete(buildServFail(query))
                    }
                }
            )
            return future.get(4, TimeUnit.SECONDS)
        } catch (_: Exception) {
            cancel.cancel()
            return buildServFail(query)
        }
    }
}
