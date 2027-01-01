package io.github.beingnoability.aegisbox.core

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Internal JNI wrapper for filesystem-path AF_UNIX sockets backed by libaegis_ipc.so.
 * Kept internal so callers always go through FD-race-safe UnixServerSocket / UnixClientSocket.
 */
internal object NativeUnixSocket {
    init {
        System.loadLibrary("aegis_ipc")
    }

    @JvmStatic
    external fun nativeBindListen(path: String, mode: Int): Int

    @JvmStatic
    external fun nativeAccept(serverFd: Int, expectedUid: Int): Int

    @JvmStatic
    external fun nativeRead(fd: Int, buf: ByteArray, off: Int, len: Int): Int

    @JvmStatic
    external fun nativeWriteAll(fd: Int, buf: ByteArray, off: Int, len: Int)

    @JvmStatic
    external fun nativeSendWithFd(fd: Int, buf: ByteArray, off: Int, len: Int, sendFd: Int)

    @JvmStatic
    external fun nativeSetTimeouts(fd: Int, readTimeoutMs: Int, writeTimeoutMs: Int)

    @JvmStatic
    external fun nativeShutdown(fd: Int)

    @JvmStatic
    external fun nativeClose(fd: Int)
}

/**
 * Synchronized FD holder that eliminates FD-reuse races between blocking read/write/accept and close():
 * close() invokes shutdown(fd, SHUT_RDWR) immediately to unblock active syscalls, waits for all
 * active callers to drain, and ONLY THEN closes the underlying numeric file descriptor!
 */
private class SafeFd(rawFd: Int) {
    private val lock = Object()
    private var fd: Int = rawFd
    private var closing: Boolean = false
    private var activeOps: Int = 0

    inline fun <T> withFd(block: (Int) -> T): T {
        val current = acquire()
        if (current < 0) throw IOException("socket closed")
        try {
            return block(current)
        } finally {
            release()
        }
    }

    fun acquire(): Int = synchronized(lock) {
        if (closing || fd < 0) return -1
        activeOps++
        fd
    }

    fun release() = synchronized(lock) {
        activeOps--
        if (activeOps == 0 && closing) {
            lock.notifyAll()
        }
    }

    fun close() {
        val toClose: Int
        synchronized(lock) {
            if (closing || fd < 0) return
            closing = true
            toClose = fd
        }
        // Unblock any blocking accept/read/write without releasing numeric FD yet
        NativeUnixSocket.nativeShutdown(toClose)
        synchronized(lock) {
            while (activeOps > 0) {
                runCatching { lock.wait(200) }
            }
            fd = -1
        }
        NativeUnixSocket.nativeClose(toClose)
    }
}

class UnixServerSocket(val path: String, mode: Int = 0b110_000_000 /* 0600 */) : Closeable {
    private val safeFd = SafeFd(NativeUnixSocket.nativeBindListen(path, mode))

    @Throws(IOException::class)
    fun accept(expectedPeerUid: Int = 0): UnixClientSocket {
        val cfd = safeFd.withFd { sfd -> NativeUnixSocket.nativeAccept(sfd, expectedPeerUid) }
        return UnixClientSocket(cfd)
    }

    override fun close() {
        safeFd.close()
    }
}

class UnixClientSocket(rawFd: Int) : Closeable {
    private val safeFd = SafeFd(rawFd)

    val inputStream: InputStream = object : InputStream() {
        private val single = ByteArray(1)
        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val cur = safeFd.acquire()
            if (cur < 0) return -1
            return try {
                val n = NativeUnixSocket.nativeRead(cur, b, off, len)
                if (n == 0) -1 else n
            } finally {
                safeFd.release()
            }
        }
    }

    val outputStream: OutputStream = object : OutputStream() {
        private val single = ByteArray(1)
        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            safeFd.withFd { cur ->
                NativeUnixSocket.nativeWriteAll(cur, b, off, len)
            }
        }
    }

    @Throws(IOException::class)
    fun setTimeouts(readTimeoutMs: Int = -1, writeTimeoutMs: Int = -1) {
        safeFd.withFd { cur ->
            NativeUnixSocket.nativeSetTimeouts(cur, readTimeoutMs, writeTimeoutMs)
        }
    }

    @Throws(IOException::class)
    fun sendWithFd(payload: ByteArray, sendFd: Int = -1) {
        require(payload.isNotEmpty() && payload.size <= 1024) {
            "sendWithFd payload size (${payload.size}) out of valid bounds (1..1024)"
        }
        safeFd.withFd { cur ->
            NativeUnixSocket.nativeSendWithFd(cur, payload, 0, payload.size, sendFd)
        }
    }

    @Throws(IOException::class)
    fun readExact(buf: ByteArray, off: Int = 0, len: Int = buf.size) {
        var done = 0
        while (done < len) {
            val n = inputStream.read(buf, off + done, len - done)
            if (n <= 0) throw EOFException("unexpected EOF on unix socket")
            done += n
        }
    }

    override fun close() {
        safeFd.close()
    }
}
