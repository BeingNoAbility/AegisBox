package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DriverImportErrorReason
import io.github.beingnoability.aegisbox.core.DriverImportException
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.IncomingShareParser
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.SharedExchangeItem
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns OverlayFS checkpoints, bidirectional `~/Exchange` SAF file transfer (including
 * zero-temp-file reverse-streamed exports), `.abox` SAF backup/restore, and external GPU
 * driver overlay import/removal for [InstancesController].
 */
internal class InstanceExchangeController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val detachResourcesForInstance: (Int) -> Unit,
    private val resolveHostName: (Int) -> String,
    private val refreshConfigs: () -> Unit,
    private val refreshDaemonState: () -> Unit,
) {
    private val exchangeTransferActive = AtomicBoolean(false)

    companion object {
        private const val STAGING_BUFFER_BYTES = 64 * 1024
        private const val FALLBACK_MAX_STAGED_BYTES = 2L * DiskStorageStats.GIB
    }

    fun createCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_creating, cfg.name)) }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                val deltaGb = DiskStorageStats.recommendedDeltaSizeGb(
                    cfg.sizeGb,
                    stateFlow.value.hostStorage.safeMaxLinuxGb,
                )
                val deltaFile = vault.allocateCheckpointDelta(cfg.id, deltaGb)
                daemon.createCheckpoint(deltaFile.absolutePath, "ov_${cfg.id}")
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_created, cfg.name), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun rollbackCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_rolling_back, cfg.name)) }
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                vault.deleteCheckpointDelta(cfg.id)
                vault.updateInstanceAppliedMirrorKey(cfg.id, "")
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_rolled_back, cfg.name), busy = false)
                        .copy(commitNeedsBaseExpandIds = it.commitNeedsBaseExpandIds - cfg.id)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_checkpoint_rollback_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun commitCheckpoint(cfg: InstanceConfig) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_checkpoint_committing)) }
            try {
                detachResourcesForInstance(cfg.id)
                daemon.commitCheckpoint(cfg.id, cfg.imagePath, cfg.deltaImagePath)
                vault.deleteCheckpointDelta(cfg.id)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_committed), busy = false)
                        .copy(commitNeedsBaseExpandIds = it.commitNeedsBaseExpandIds - cfg.id)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                val raw = e.message.orEmpty()
                val needsBaseExpand = raw.contains("insufficient free space", ignoreCase = true)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_checkpoint_commit_failed, raw), busy = false)
                        .copy(
                            commitNeedsBaseExpandIds = if (needsBaseExpand) {
                                it.commitNeedsBaseExpandIds + cfg.id
                            } else {
                                it.commitNeedsBaseExpandIds
                            }
                        )
                }
            }
        }
    }

    fun sendSafFileToExchange(instId: Int, uri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (!exchangeTransferActive.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_exchange_copying)) }
            val staged = newStagingFile()
            try {
                val rawName = resolveSafDisplayName(uri, "shared_${System.currentTimeMillis()}.bin")
                val displayName = IncomingShareParser.sanitizeExchangeFilename(rawName)
                val daemonName = IncomingShareParser.toDaemonExchangeFilename(displayName, index = 1)
                val hostName = resolveHostName(instId)
                val stagedSize = copyUriToStagedFileBounded(uri, staged, computeMaxStagedFileBytes())
                daemon.copyExchangeFile(instId, staged.absolutePath, daemonName)
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(
                            R.string.msg_exchange_copied,
                            displayName,
                            DiskStorageStats.formatFileSize(stagedSize),
                            hostName,
                        ),
                        busy = false,
                    )
                }
            } catch (ce: CancellationException) {
                stateFlow.update { it.copy(busy = false, busyProgress = null, busyLabel = null) }
                throw ce
            } catch (e: Exception) {
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(R.string.msg_exchange_failed, formatExchangeTransferError(e)),
                        busy = false,
                    )
                }
            } finally {
                runCatching { staged.delete() }
                exchangeTransferActive.set(false)
            }
        }
    }

    fun sendSafFilesToExchange(instId: Int, items: List<SharedExchangeItem>) {
        val boundedItems = items.take(IncomingShareParser.MAX_SHARED_FILES)
        if (boundedItems.isEmpty()) return
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (!exchangeTransferActive.compareAndSet(false, true)) return
        val uniqueDisplayNames = IncomingShareParser.disambiguateFilenames(
            boundedItems.mapIndexed { idx, item ->
                IncomingShareParser.sanitizeExchangeFilename(item.displayName, index = idx + 1)
            },
        )
        val daemonNames = IncomingShareParser.disambiguateDaemonFilenames(uniqueDisplayNames)
        scope.launch(Dispatchers.IO) {
            val total = boundedItems.size
            val hostName = resolveHostName(instId)
            var succeeded = 0
            var failed = 0
            var totalBytes = 0L
            var firstError: String? = null
            try {
                for (idx in boundedItems.indices) {
                    val item = boundedItems[idx]
                    val displayName = uniqueDisplayNames[idx]
                    val daemonName = daemonNames[idx]
                    stateFlow.update {
                        it.withBusy(
                            label = UiText.Res(R.string.msg_exchange_batch_progress, idx + 1, total, displayName),
                            progress = (idx.toFloat() / total.toFloat()).coerceIn(0.02f, 0.99f),
                        )
                    }
                    if (!IncomingShareParser.isAllowedShareUri(item.uri, app.packageName)) {
                        failed++
                        if (firstError == null) firstError = app.getString(R.string.share_err_blocked_uri)
                        continue
                    }
                    val staged = newStagingFile()
                    try {
                        val written = copyUriToStagedFileBounded(item.uri, staged, computeMaxStagedFileBytes())
                        daemon.copyExchangeFile(instId, staged.absolutePath, daemonName)
                        succeeded++
                        totalBytes += written
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        failed++
                        if (firstError == null) firstError = formatExchangeTransferError(e)
                    } finally {
                        runCatching { staged.delete() }
                    }
                }
                val banner = when {
                    succeeded == total -> UiText.Res(
                        R.string.msg_exchange_batch_done,
                        succeeded,
                        DiskStorageStats.formatFileSize(totalBytes),
                        hostName,
                    )
                    succeeded > 0 -> UiText.Res(
                        R.string.msg_exchange_batch_partial,
                        succeeded,
                        total,
                        hostName,
                        failed,
                    )
                    else -> UiText.Res(R.string.msg_exchange_failed, firstError.orEmpty())
                }
                stateFlow.update { it.withBanner(banner, busy = false) }
            } catch (ce: CancellationException) {
                stateFlow.update { it.copy(busy = false, busyProgress = null, busyLabel = null) }
                throw ce
            } finally {
                exchangeTransferActive.set(false)
            }
        }
    }

    fun listExchangeFiles(
        id: Int,
        onResult: ((Result<List<ExchangeFileEntry>>) -> Unit)? = null,
    ) {
        if (!daemon.isConnected) {
            val err = IllegalStateException("Daemon not connected")
            stateFlow.update {
                it.copy(
                    exchangeFilesLoadingInstanceId = if (it.exchangeFilesLoadingInstanceId == id) null else it.exchangeFilesLoadingInstanceId,
                    exchangeFilesErrorByInstance = it.exchangeFilesErrorByInstance + (id to UiText.Res(R.string.msg_connect_first)),
                )
            }
            onResult?.invoke(Result.failure(err))
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.copy(
                    exchangeFilesLoadingInstanceId = id,
                    exchangeFilesErrorByInstance = it.exchangeFilesErrorByInstance - id,
                )
            }
            val result = runCatching { daemon.listExchangeFiles(id) }
            result.onSuccess { files ->
                stateFlow.update { cur ->
                    cur.copy(
                        exchangeFilesLoadingInstanceId = if (cur.exchangeFilesLoadingInstanceId == id) null else cur.exchangeFilesLoadingInstanceId,
                        exchangeFilesByInstance = cur.exchangeFilesByInstance + (id to files),
                        exchangeFilesErrorByInstance = cur.exchangeFilesErrorByInstance - id,
                    )
                }
            }.onFailure { e ->
                val msg = UiText.Res(R.string.detail_export_exchange_list_failed, e.message.orEmpty())
                stateFlow.update { cur ->
                    cur.copy(
                        exchangeFilesLoadingInstanceId = if (cur.exchangeFilesLoadingInstanceId == id) null else cur.exchangeFilesLoadingInstanceId,
                        exchangeFilesErrorByInstance = cur.exchangeFilesErrorByInstance + (id to msg),
                    )
                }
            }
            if (onResult != null) {
                withContext(Dispatchers.Main) { onResult(result) }
            }
        }
    }

    fun exportExchangeFileToUri(id: Int, guestFilename: String, uri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        val hostName = resolveHostName(id)
        scope.launch(Dispatchers.IO) {
            stateFlow.update {
                it.withBusy(UiText.Res(R.string.detail_export_exchange_exporting, guestFilename, DiskStorageStats.formatFileSize(0L)))
            }
            val cr = app.contentResolver
            try {
                val os = cr.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Cannot open SAF output stream")
                val res = os.use { out ->
                    daemon.exportExchangeFileToStream(id, guestFilename, out) { bytes ->
                        stateFlow.update {
                            it.withBusy(
                                UiText.Res(
                                    R.string.detail_export_exchange_exporting,
                                    guestFilename,
                                    DiskStorageStats.formatFileSize(bytes),
                                )
                            )
                        }
                    }
                }
                val exportedName = res.guestFilename.ifBlank { guestFilename }
                stateFlow.update {
                    it.withBanner(
                        UiText.Res(
                            R.string.detail_export_exchange_success,
                            exportedName,
                            hostName,
                            DiskStorageStats.formatFileSize(res.bytesExported),
                        ),
                        busy = false,
                    )
                }
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(cr, uri) }
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.detail_export_exchange_failed, e.message.orEmpty()), busy = false)
                }
            }
        }
    }

    fun exportBackupViaSaf(cfg: InstanceConfig, safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        if (cfg.hasCheckpoint) {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, safUri) }
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_need_commit, cfg.name), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_preparing, cfg.name)) }
            val cr = app.contentResolver
            try {
                if (stateFlow.value.liveStatuses.containsKey(cfg.id)) {
                    detachResourcesForInstance(cfg.id)
                    daemon.stopInstance(cfg.id)
                }
                val os = cr.openOutputStream(safUri, "w") ?: throw IllegalStateException("Cannot open SAF output stream")
                val manifest = os.use { out ->
                    daemon.exportBackupToStream(cfg, out) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_exporting, cfg.name, mb)) }
                    }
                }
                val sha = manifest.rootfsSha256.take(12)
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_exported, cfg.name, sha), busy = false) }
                refreshDaemonState()
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(cr, safUri) }
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_export_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun importBackupViaSaf(safUri: Uri) {
        if (!daemon.isConnected) {
            stateFlow.update { it.withBanner(UiText.Res(R.string.msg_connect_first), busy = false) }
            return
        }
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_opening)) }
            val (slotId, imgFile) = vault.prepareRestoreSlot()
            try {
                val inp = app.contentResolver.openInputStream(safUri)
                    ?: throw IllegalStateException("Cannot open selected .abox SAF URI")
                val manifest = inp.use { stream ->
                    daemon.importBackupFromStream(imgFile.absolutePath, stream) { bytes ->
                        val mb = bytes / (1024.0 * 1024.0)
                        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_backup_restoring, mb)) }
                    }
                }
                val cfg = vault.commitRestoredSlot(slotId, manifest)
                stateFlow.update {
                    it.withBanner(UiText.Res(R.string.msg_backup_restored, cfg.name, cfg.distro), busy = false)
                }
                refreshDaemonState()
            } catch (e: Exception) {
                vault.discardRestoreSlot(slotId)
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_backup_restore_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun importDriverOverlayViaSaf(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            stateFlow.update { it.withBusy(UiText.Res(R.string.msg_driver_importing)) }
            try {
                val displayName = resolveSafDisplayName(uri, "turnip_driver_${System.currentTimeMillis()}.so")
                val inp = app.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open driver SAF URI")
                val profile = vault.importDriverProfile(displayName, inp)
                refreshConfigs()
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_imported, profile), busy = false) }
            } catch (e: DriverImportException) {
                refreshConfigs()
                val errRes = when (e.reason) {
                    DriverImportErrorReason.BIONIC_INCOMPATIBLE -> R.string.msg_driver_err_bionic
                    DriverImportErrorReason.WRONG_ARCH -> R.string.msg_driver_err_arch
                    DriverImportErrorReason.EMPTY_ARCHIVE -> R.string.msg_driver_err_empty
                    DriverImportErrorReason.INVALID_ELF -> R.string.msg_driver_err_invalid
                }
                stateFlow.update { it.withBanner(UiText.Res(errRes), busy = false) }
            } catch (e: Exception) {
                stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_import_failed, e.message.orEmpty()), busy = false) }
            }
        }
    }

    fun deleteDriverProfile(profile: String) {
        vault.deleteDriverProfile(profile)
        refreshConfigs()
        stateFlow.update { it.withBanner(UiText.Res(R.string.msg_driver_removed, profile)) }
    }

    private fun newStagingFile(): File {
        val dir = vault.cacheRoot.apply { mkdirs() }
        return File(dir, "xchg_${UUID.randomUUID()}.tmp")
    }

    private fun computeMaxStagedFileBytes(): Long {
        val dir = vault.cacheRoot.apply { mkdirs() }
        val live = DiskStorageStats.fromProbeOrFallback(probeJson = null, fallbackDir = dir)
        val total = if (live.totalBytes > 0L) live.totalBytes else stateFlow.value.hostStorage.totalBytes
        val avail = if (live.totalBytes > 0L) live.availBytes else stateFlow.value.hostStorage.availBytes
        if (total <= 0L) return FALLBACK_MAX_STAGED_BYTES
        val reserve = DiskStorageStats.hostReserveBytes(total)
        return (avail - reserve).coerceAtLeast(0L)
    }

    private class ExchangeUriReadException(cause: Throwable? = null) : IOException(cause)

    private fun isUriReadDeniedError(e: Throwable): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is SecurityException || cur is ExchangeUriReadException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun formatExchangeTransferError(e: Throwable): String {
        if (isUriReadDeniedError(e)) {
            return app.getString(R.string.msg_exchange_read_denied)
        }
        val raw = e.message.orEmpty()
        if (
            raw.contains("Permission Denial", ignoreCase = true) ||
            raw.contains("grantUriPermission", ignoreCase = true) ||
            raw.contains("content://", ignoreCase = true)
        ) {
            return app.getString(R.string.msg_exchange_read_denied)
        }
        return raw
    }

    private fun copyUriToStagedFileBounded(uri: Uri, staged: File, maxBytes: Long): Long {
        if (maxBytes <= 0L) {
            throw IllegalStateException("Insufficient host storage space (safety reserve active)")
        }
        val inp = try {
            app.contentResolver.openInputStream(uri)
        } catch (se: SecurityException) {
            throw ExchangeUriReadException(se)
        } catch (fnf: FileNotFoundException) {
            throw ExchangeUriReadException(fnf)
        } catch (iae: IllegalArgumentException) {
            throw ExchangeUriReadException(iae)
        } ?: throw ExchangeUriReadException()
        var total = 0L
        val buf = ByteArray(STAGING_BUFFER_BYTES)
        inp.use { stream ->
            FileOutputStream(staged).use { out ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("Exchange file transfer cancelled")
                    }
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes) {
                        throw IllegalStateException(
                            "Shared file exceeds available storage safety margin (${DiskStorageStats.formatFileSize(maxBytes)})",
                        )
                    }
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
        return total
    }

    private fun resolveSafDisplayName(uri: Uri, fallback: String): String {
        var displayName = fallback
        runCatching {
            app.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    val n = c.getString(idx)
                    if (!n.isNullOrBlank()) displayName = n
                }
            }
        }
        return displayName
    }
}
