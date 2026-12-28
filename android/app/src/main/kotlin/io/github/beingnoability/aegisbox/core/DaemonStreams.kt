package io.github.beingnoability.aegisbox.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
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
    private val backupSeq = AtomicInteger(1)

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
            val resp = transport.sendRpc(DaemonWireBuilder.openPty(id, sockPath, cols, rows, "/bin/sh"))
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
}
