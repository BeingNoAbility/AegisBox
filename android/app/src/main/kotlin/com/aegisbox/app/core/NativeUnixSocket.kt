package com.aegisbox.app.core

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Filesystem-path AF_UNIX socket bridge backed by libaegis_ipc.so.
 * Avoids Android LocalServerSocket's abstract @namespace sockets so SELinux Enforcing
 * reverse-connect and Landlock ABI v6 LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET work cleanly.
 */
object NativeUnixSocket {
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
    external fun nativeClose(fd: Int)
}

class UnixServerSocket(val path: String, mode: Int = 0b110_000_000 /* 0600 */) : Closeable {
    private val fd = AtomicInteger(NativeUnixSocket.nativeBindListen(path, mode))

    @Throws(IOException::class)
    fun accept(expectedPeerUid: Int = 0): UnixClientSocket {
        val sfd = fd.get()
        if (sfd < 0) throw IOException("server socket closed")
        val cfd = NativeUnixSocket.nativeAccept(sfd, expectedPeerUid)
        return UnixClientSocket(cfd)
    }

    override fun close() {
        val prev = fd.getAndSet(-1)
        if (prev >= 0) {
            NativeUnixSocket.nativeClose(prev)
        }
    }
}

class UnixClientSocket(rawFd: Int) : Closeable {
    private val fd = AtomicInteger(rawFd)

    val inputStream: InputStream = object : InputStream() {
        private val single = ByteArray(1)
        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val cur = fd.get()
            if (cur < 0) return -1
            val n = NativeUnixSocket.nativeRead(cur, b, off, len)
            return if (n == 0) -1 else n
        }
    }

    val outputStream: OutputStream = object : OutputStream() {
        private val single = ByteArray(1)
        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val cur = fd.get()
            if (cur < 0) throw IOException("socket closed")
            NativeUnixSocket.nativeWriteAll(cur, b, off, len)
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
        val prev = fd.getAndSet(-1)
        if (prev >= 0) {
            NativeUnixSocket.nativeClose(prev)
        }
    }
}
