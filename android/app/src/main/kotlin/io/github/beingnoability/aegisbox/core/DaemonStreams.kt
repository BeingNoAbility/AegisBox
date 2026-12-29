package io.github.beingnoability.aegisbox.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Streaming binary reverse-connect channels (`exportBackupToStream`, `importBackupFromStream`,
 * and interactive `openPty` emitting unmodified raw byte frames for VT100 terminal emulators).
 */
class DaemonStreams(
    private val vault: VaultStore,
    private val transport: DaemonTransport,
    private val executor: ExecutorService,
) {
    private val ptySeq = AtomicInteger(1)
    private val execStreamSeq = AtomicInteger(1)
    private val backupSeq = AtomicInteger(1)
    private val exchangeSeq = AtomicInteger(1)

    /**
     * Stream a stopped instance's sparse ext4 `rootfs.img` directly from `aegisd` into an Android SAF
     * `OutputStream` as a `.abox` (`tar.zst` + `AGSP` sparse extents + SHA-256) with ZERO `/data` temp file!
     */
    fun exportBackupToStream(
        cfg: InstanceConfig,
        output: OutputStream,
        onBytes: (Long) -> Unit = {},
    ): BackupManifestDto {
        val sockPath = vault.newBackupSocketPath(backupSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val pumpFuture = executor.submit<Long> {
            val client = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(client)
            try {
                client.use { c ->
                    val peerTok = ByteArray(64)
                    c.readExact(peerTok)
                    if (!TokenDeriver.constantTimeEquals(peerTok, tokenBytes)) {
                        throw IOException("backup export mutual token mismatch")
                    }
                    c.outputStream.write(tokenBytes)
                    val buf = ByteArray(65536)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = c.inputStream.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 350L) {
                            lastReport = now
                            onBytes(total)
                        }
                    }
                    output.flush()
                    onBytes(total)
                    total
                }
            } finally {
                activeClientRef.set(null)
            }
        }
        try {
            val resp = transport.sendRpc(DaemonWireBuilder.exportBackup(cfg, sockPath, token))
            if (resp.status != "ok") {
                pumpFuture.cancel(true)
                runCatching { activeClientRef.getAndSet(null)?.close() }
                throw IOException(resp.message.ifBlank { "export_backup failed" })
            }
            pumpFuture.get(30, TimeUnit.SECONDS)
            return resp.backupManifest ?: throw IOException("export_backup missing backup_manifest")
        } finally {
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
        }
    }

    /**
     * Stream-restore a `.abox` archive directly from an Android SAF `InputStream` into an App-preallocated
     * sparse `rootfs.img` (preserving App UID + `app_data_file` MCS label & F2FS holes).
     */
    fun importBackupFromStream(
        imagePath: String,
        input: InputStream,
        onBytes: (Long) -> Unit = {},
    ): BackupManifestDto {
        val sockPath = vault.newBackupSocketPath(backupSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val pumpFuture = executor.submit<Long> {
            val client = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(client)
            try {
                client.use { c ->
                    val peerTok = ByteArray(64)
                    c.readExact(peerTok)
                    if (!TokenDeriver.constantTimeEquals(peerTok, tokenBytes)) {
                        throw IOException("backup import mutual token mismatch")
                    }
                    c.outputStream.write(tokenBytes)
                    val buf = ByteArray(65536)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        c.outputStream.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 350L) {
                            lastReport = now
                            onBytes(total)
                        }
                    }
                    onBytes(total)
                    total
                }
            } finally {
                activeClientRef.set(null)
            }
        }
        try {
            val resp = transport.sendRpc(DaemonWireBuilder.importBackup(imagePath, sockPath, token))
            if (resp.status != "ok") {
                pumpFuture.cancel(true)
                runCatching { activeClientRef.getAndSet(null)?.close() }
                throw IOException(resp.message.ifBlank { "import_backup failed" })
            }
            pumpFuture.get(30, TimeUnit.SECONDS)
            return resp.backupManifest ?: throw IOException("import_backup missing backup_manifest")
        } finally {
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
        }
    }

    /**
     * Stream a single file from a running instance's `/home/aegis/Exchange/` directly into an
     * Android SAF [OutputStream] over an App-owned `0600` `AF_UNIX` reverse-connect socket with
     * mutual 64-byte token authentication and ZERO intermediate `/data` temp files.
     */
    fun exportExchangeFileToStream(
        id: Int,
        guestFilename: String,
        output: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): ExchangeExportResult {
        val sockPath = vault.newExchangeExportSocketPath(exchangeSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val pumpFuture = executor.submit<Long> {
            val client = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(client)
            try {
                client.use { c ->
                    val peerTok = ByteArray(64)
                    c.readExact(peerTok)
                    if (!TokenDeriver.constantTimeEquals(peerTok, tokenBytes)) {
                        throw IOException("exchange export mutual token mismatch")
                    }
                    c.outputStream.write(tokenBytes)
                    val buf = ByteArray(65536)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = c.inputStream.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250L) {
                            lastReport = now
                            onProgress(total)
                        }
                    }
                    output.flush()
                    onProgress(total)
                    total
                }
            } finally {
                activeClientRef.set(null)
            }
        }
        try {
            val resp = transport.sendRpc(
                DaemonWireBuilder.exportExchangeFile(id, guestFilename, sockPath, token)
            )
            if (resp.status != "ok") {
                pumpFuture.cancel(true)
                runCatching { activeClientRef.getAndSet(null)?.close() }
                throw IOException(resp.message.ifBlank { "export_exchange_file failed" })
            }
            val streamed = pumpFuture.get(30, TimeUnit.SECONDS)
            return resp.exchangeExport
                ?: ExchangeExportResult(guestFilename = guestFilename, bytesExported = streamed)
        } finally {
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
        }
    }

    /**
     * Attach an interactive PTY session emitting unmodified raw byte frames to [onOutputBytes].
     */
    fun openPty(
        id: Int,
        cols: Int,
        rows: Int,
        onOutputBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): PtyHandle {
        val sockPath = vault.newPtySocketPath(ptySeq.getAndIncrement())
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val acceptFuture = executor.submit<UnixClientSocket> {
            srv.accept(expectedPeerUid = 0)
        }

        val client = try {
            val resp = transport.sendRpc(DaemonWireBuilder.openPty(id, sockPath, cols, rows, shell = null))
            if (resp.status != "ok") {
                throw IOException(resp.message.ifBlank { "open_pty failed" })
            }
            acceptFuture.get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            acceptFuture.cancel(true)
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
            throw if (e is IOException) e else IOException("open_pty accept timeout/error: ${e.message}", e)
        }
        val session = PtySession(client, srv, File(sockPath))

        executor.execute {
            val hdr = ByteArray(1)
            val four = ByteArray(4)
            try {
                while (true) {
                    client.readExact(hdr)
                    when (hdr[0].toInt() and 0xFF) {
                        0x01 -> {
                            client.readExact(four)
                            val len = ByteBuffer.wrap(four).int
                            if (len <= 0 || len > 1024 * 1024) break
                            val data = ByteArray(len)
                            client.readExact(data)
                            onOutputBytes(data)
                        }
                        0x03 -> {
                            client.readExact(four)
                            val code = ByteBuffer.wrap(four).int
                            onExit(code)
                            break
                        }
                        else -> break
                    }
                }
            } catch (_: Exception) {
                onExit(-1)
            } finally {
                session.close()
            }
        }
        return session
    }

    /**
     * Start a non-blocking reverse-connected streaming guest command (`ControlRequest::ExecStream`).
     * Uses mutual `SO_PEERCRED` + 256-bit token authentication on an App-owned `0600` socket.
     * Calling [ExecStreamHandle.cancel] closes the socket and signals `aegisd` to terminate `-pgid`.
     */
    fun openExecStream(
        id: Int,
        laneB: Boolean,
        argv: List<String>,
        cwd: String = "/",
        exclusive: Boolean = true,
        onLine: (line: String, isStderr: Boolean) -> Unit,
        onExit: (exitCode: Int) -> Unit = {},
    ): ExecStreamHandle {
        val sockPath = vault.newExecStreamSocketPath(execStreamSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val acceptFuture = executor.submit<UnixClientSocket> {
            val c = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(c)
            try {
                val peerLine = ByteArray(65)
                c.readExact(peerLine)
                val peerTok = peerLine.copyOfRange(0, 64)
                if (peerLine[64] != '\n'.code.toByte() || !TokenDeriver.constantTimeEquals(peerTok, tokenBytes)) {
                    throw IOException("exec_stream mutual token mismatch")
                }
                c.outputStream.write("OK\n".toByteArray(Charsets.US_ASCII))
                c.outputStream.flush()
                c
            } catch (e: Exception) {
                activeClientRef.compareAndSet(c, null)
                runCatching { c.close() }
                throw e
            }
        }

        val client = try {
            val resp = transport.sendRpc(
                DaemonWireBuilder.execStream(
                    id = id,
                    laneB = laneB,
                    argv = argv,
                    cwd = cwd,
                    streamSocketPath = sockPath,
                    token = token,
                    exclusive = exclusive,
                )
            )
            if (resp.status != "ok") {
                val codePrefix = resp.code?.takeIf { it.isNotBlank() }?.let { "$it: " }.orEmpty()
                throw IOException("$codePrefix${resp.message.ifBlank { "exec_stream failed" }}")
            }
            acceptFuture.get(8, TimeUnit.SECONDS)
        } catch (e: Exception) {
            acceptFuture.cancel(true)
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
            throw if (e is IOException) e else IOException("exec_stream accept timeout/error: ${e.message}", e)
        }

        val exitLatch = CountDownLatch(1)
        val exitCodeRef = AtomicInteger(-1)
        val closed = AtomicBoolean(false)
        val sockFile = File(sockPath)
        val closeAll = {
            if (closed.compareAndSet(false, true)) {
                runCatching { client.close() }
                runCatching { srv.close() }
                runCatching { sockFile.delete() }
            }
        }

        val handle = object : ExecStreamHandle {
            override fun cancel() {
                closeAll()
            }

            override fun awaitExit(timeoutMs: Long): Int {
                val finished = exitLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    cancel()
                    exitLatch.await(5_000L, TimeUnit.MILLISECONDS)
                }
                return exitCodeRef.get()
            }

            override fun close() = cancel()
        }

        executor.execute {
            val hdr = ByteArray(1)
            val four = ByteArray(4)
            val stdoutCarry = StringBuilder()
            val stderrCarry = StringBuilder()
            fun flushChunk(carry: StringBuilder, text: String, isStderr: Boolean) {
                carry.append(text.replace('\r', '\n'))
                while (true) {
                    val idx = carry.indexOf('\n')
                    if (idx < 0) break
                    val line = carry.substring(0, idx)
                    carry.delete(0, idx + 1)
                    if (line.isNotBlank()) onLine(line, isStderr)
                }
            }
            var finalCode = -1
            try {
                while (true) {
                    client.readExact(hdr)
                    client.readExact(four)
                    val len = ByteBuffer.wrap(four).int
                    when (hdr[0].toInt() and 0xFF) {
                        0x01, 0x02 -> {
                            if (len < 0 || len > 1024 * 1024) break
                            val data = ByteArray(len)
                            if (len > 0) client.readExact(data)
                            val isErr = (hdr[0].toInt() and 0xFF) == 0x02
                            flushChunk(if (isErr) stderrCarry else stdoutCarry, String(data, Charsets.UTF_8), isErr)
                        }
                        0x03 -> {
                            if (len == 4) {
                                client.readExact(four)
                                finalCode = ByteBuffer.wrap(four).int
                            }
                            break
                        }
                        else -> break
                    }
                }
            } catch (_: Exception) {
                // Stream closed by cancel() or disconnect
            } finally {
                if (stdoutCarry.isNotBlank()) onLine(stdoutCarry.toString(), false)
                if (stderrCarry.isNotBlank()) onLine(stderrCarry.toString(), true)
                exitCodeRef.set(finalCode)
                closeAll()
                exitLatch.countDown()
                runCatching { onExit(finalCode) }
            }
        }
        return handle
    }
}
