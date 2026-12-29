package io.github.beingnoability.aegisbox.core

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Bidirectional tunnel pumps and mutual-auth Unix handshake extracted from [AegisVpnProxy]
 * so both TCP and authenticated `vpn_proxy.sock` tunnels enforce idle timeouts and synchronous
 * worker join before releasing concurrency slots.
 */
internal object AegisVpnProxyRelay {
    fun performUnixBridgeHandshake(
        inp: InputStream,
        out: OutputStream,
        expectedToken: ByteArray,
    ): Boolean {
        if (expectedToken.size != 64) return false
        val recvToken = try { AegisVpnProxy.readExact(inp, 64) } catch (_: Exception) { return false }
        if (!TokenDeriver.constantTimeEquals(recvToken, expectedToken)) return false
        out.write(expectedToken)
        out.flush()
        return true
    }

    fun relayTcpBidirectional(
        running: AtomicBoolean,
        workerExec: ExecutorService,
        idleTimeoutMs: Long,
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
                        if (System.currentTimeMillis() - lastActivityMs.get() >= idleTimeoutMs) break
                        continue
                    }
                    if (n <= 0) break
                    lastActivityMs.set(System.currentTimeMillis())
                    uOut.write(buf, 0, n); uOut.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { upSock.shutdownOutput() }
            }
        }
        val buf = ByteArray(16384)
        try {
            while (running.get()) {
                val n = try { uIn.read(buf) } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivityMs.get() >= idleTimeoutMs) break
                    continue
                }
                if (n <= 0) break
                lastActivityMs.set(System.currentTimeMillis())
                cOut.write(buf, 0, n); cOut.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { clientSock.shutdownInput() }
            runCatching { upSock.close() }
            runCatching { f.get(5L, TimeUnit.SECONDS) }
        }
    }

    fun relayUnixBidirectional(
        running: AtomicBoolean,
        workerExec: ExecutorService,
        idleTimeoutMs: Long,
        client: UnixClientSocket,
        cIn: InputStream,
        cOut: OutputStream,
        upSock: Socket,
    ) {
        val uIn = upSock.getInputStream()
        val uOut = upSock.getOutputStream()
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val upToClient = workerExec.submit {
            val buf = ByteArray(16384)
            try {
                while (running.get()) {
                    val n = try { uIn.read(buf) } catch (_: SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastActivityMs.get() >= idleTimeoutMs) break
                        continue
                    }
                    if (n <= 0) break
                    lastActivityMs.set(System.currentTimeMillis())
                    cOut.write(buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { client.close() }
            }
        }
        val buf = ByteArray(16384)
        var clientEofClean = false
        try {
            while (running.get()) {
                val n = try { cIn.read(buf) } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivityMs.get() >= idleTimeoutMs) break
                    continue
                }
                if (n <= 0) {
                    clientEofClean = true
                    break
                }
                lastActivityMs.set(System.currentTimeMillis())
                uOut.write(buf, 0, n); uOut.flush()
            }
            if (clientEofClean && running.get()) {
                runCatching { upSock.shutdownOutput() }
                runCatching { upToClient.get(30L, TimeUnit.SECONDS) }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { upSock.shutdownOutput() }
            runCatching { upSock.close() }
            runCatching { client.close() }
            runCatching { upToClient.get(5L, TimeUnit.SECONDS) }
        }
    }
}
