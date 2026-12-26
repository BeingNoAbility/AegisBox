package com.aegisbox.app.core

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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unprivileged local DNS backend (`aegis-dnsd`) bound to 127.0.0.1:<ephemeral_port> (UDP + TCP).
 * Uses Android's official DnsResolver.rawQuery() so container DNS automatically follows Wi-Fi <-> 5G,
 * IPv6 464XLAT, Private DNS (DoT), and Android VpnService routing with zero iptables modification.
 */
class AegisDnsServer(private val context: Context) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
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

        executor.execute { serveUdp(udp) }
        tcpSocket?.let { tcp -> executor.execute { serveTcp(tcp) } }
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
                executor.execute {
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
                executor.execute {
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
                executor,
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

    private fun buildServFail(query: ByteArray): ByteArray {
        val resp = query.copyOf(12)
        resp[2] = (resp[2].toInt() or 0x80).toByte()
        resp[3] = ((resp[3].toInt() and 0xF0) or 0x02).toByte()
        return resp
    }
}
