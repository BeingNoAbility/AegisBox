package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.OfficialTurnipStatus
import io.github.beingnoability.aegisbox.core.TurnipRuntimeDownloader
import io.github.beingnoability.aegisbox.core.TurnipStage
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class TurnipRuntimePhase { IDLE, CHECKING, DOWNLOADING, VERIFYING, REMOVING }

data class TurnipRuntimeUiState(
    val installed: Boolean = false,
    val installedVersion: String = "",
    val mesaVersion: String = "",
    val installedBytes: Long = 0L,
    val availableVersion: String? = null,
    val availableSizeBytes: Long? = null,
    val phase: TurnipRuntimePhase = TurnipRuntimePhase.IDLE,
    val progress: Float? = null, // null = indeterminate, 0f..1f = determinate
    val bytesRead: Long = 0L,
    val totalBytes: Long = -1L,
    val upToDateChecked: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * On-demand controller for the official AegisBox dual-libc Mesa Turnip KGSL runtime.
 *
 * Performs zero automatic network calls on initialization; reads local installed state
 * synchronously and runs manifest check, streaming download/verify/install, cancellation,
 * and removal exclusively on explicit user actions.
 */
class TurnipRuntimeController(
    private val vault: VaultStore,
    private val downloader: TurnipRuntimeDownloader,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class OperationHandle(
        val id: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val connection: AtomicReference<HttpURLConnection?> = AtomicReference(null),
        var job: Job? = null,
    )

    private val _state = MutableStateFlow(TurnipRuntimeUiState())
    val state: StateFlow<TurnipRuntimeUiState> = _state.asStateFlow()

    private val opLock = Any()
    private var nextOpId: Long = 0L
    private var activeOp: OperationHandle? = null

    init {
        refreshStatus()
    }

    fun refreshStatus() {
        synchronized(opLock) {
            val status = readVaultStatusSafe()
            _state.update { cur ->
                cur.copy(
                    installed = status.installed,
                    installedVersion = if (status.installed) status.version else "",
                    mesaVersion = if (status.installed) status.mesaVersion else "",
                    installedBytes = if (status.installed) status.totalBytes else 0L,
                )
            }
        }
    }

    fun checkForUpdate() {
        val op = tryStartOperation(TurnipRuntimePhase.CHECKING) ?: return
        val job = scope.launch {
            try {
                if (op.cancelled.get()) return@launch
                val manifest = withContext(ioDispatcher) {
                    downloader.fetchManifest(
                        onActiveConnection = { bindConnection(op, it) },
                    )
                }
                if (op.cancelled.get()) return@launch
                val status = withContext(ioDispatcher) { readVaultStatusSafe() }
                val hasUpdate = !status.installed || status.version != manifest.version
                finishOperationIfCurrent(op.id) {
                    it.copy(
                        installed = status.installed,
                        installedVersion = if (status.installed) status.version else "",
                        mesaVersion = if (status.installed) status.mesaVersion else "",
                        installedBytes = if (status.installed) status.totalBytes else 0L,
                        availableVersion = if (hasUpdate) manifest.version else null,
                        availableSizeBytes = if (hasUpdate) manifest.sizeBytes else null,
                        phase = TurnipRuntimePhase.IDLE,
                        progress = null,
                        bytesRead = 0L,
                        totalBytes = -1L,
                        upToDateChecked = !hasUpdate,
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                resetAfterCancelIfCurrent(op.id)
                throw e
            } catch (e: Exception) {
                if (op.cancelled.get()) {
                    resetAfterCancelIfCurrent(op.id)
                } else {
                    val status = runCatching { withContext(ioDispatcher) { readVaultStatusSafe() } }
                        .getOrElse { OfficialTurnipStatus(installed = false) }
                    finishOperationIfCurrent(op.id) {
                        it.copy(
                            installed = status.installed,
                            installedVersion = if (status.installed) status.version else "",
                            mesaVersion = if (status.installed) status.mesaVersion else "",
                            installedBytes = if (status.installed) status.totalBytes else 0L,
                            phase = TurnipRuntimePhase.IDLE,
                            progress = null,
                            bytesRead = 0L,
                            totalBytes = -1L,
                            errorMessage = sanitizeError(e),
                        )
                    }
                }
            } finally {
                op.connection.set(null)
                releaseOperationIfCurrent(op.id)
            }
        }
        attachJob(op, job)
    }

    fun downloadAndInstall() {
        val op = tryStartOperation(TurnipRuntimePhase.CHECKING) ?: return
        val job = scope.launch {
            try {
                if (op.cancelled.get()) return@launch
                val installed = withContext(ioDispatcher) {
                    downloader.downloadAndInstall(
                        onProgress = { prog ->
                            val nextPhase = when (prog.stage) {
                                TurnipStage.FETCHING_MANIFEST -> TurnipRuntimePhase.CHECKING
                                TurnipStage.DOWNLOADING -> TurnipRuntimePhase.DOWNLOADING
                                TurnipStage.VERIFYING, TurnipStage.INSTALLING -> TurnipRuntimePhase.VERIFYING
                            }
                            val fraction = if (prog.stage == TurnipStage.DOWNLOADING && prog.totalBytes > 0L) {
                                (prog.bytesRead.toFloat() / prog.totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else {
                                null
                            }
                            updateStateIfCurrent(op.id) { cur ->
                                cur.copy(
                                    phase = nextPhase,
                                    progress = fraction,
                                    bytesRead = prog.bytesRead,
                                    totalBytes = prog.totalBytes,
                                )
                            }
                        },
                        isCancelled = { op.cancelled.get() },
                        onActiveConnection = { bindConnection(op, it) },
                    )
                }
                if (op.cancelled.get()) {
                    withContext(NonCancellable + ioDispatcher) { refreshStatus() }
                    return@launch
                }
                val fresh = withContext(ioDispatcher) {
                    readVaultStatusSafe().takeIf { it.installed } ?: installed
                }
                finishOperationIfCurrent(op.id) {
                    it.copy(
                        installed = fresh.installed,
                        installedVersion = fresh.version,
                        mesaVersion = fresh.mesaVersion,
                        installedBytes = fresh.totalBytes,
                        availableVersion = null,
                        availableSizeBytes = null,
                        phase = TurnipRuntimePhase.IDLE,
                        progress = null,
                        bytesRead = 0L,
                        totalBytes = -1L,
                        upToDateChecked = true,
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                resetAfterCancelIfCurrent(op.id)
                throw e
            } catch (e: Exception) {
                if (op.cancelled.get()) {
                    resetAfterCancelIfCurrent(op.id)
                } else {
                    val fresh = runCatching { withContext(ioDispatcher) { readVaultStatusSafe() } }
                        .getOrElse { OfficialTurnipStatus(installed = false) }
                    finishOperationIfCurrent(op.id) {
                        it.copy(
                            installed = fresh.installed,
                            installedVersion = if (fresh.installed) fresh.version else "",
                            mesaVersion = if (fresh.installed) fresh.mesaVersion else "",
                            installedBytes = if (fresh.installed) fresh.totalBytes else 0L,
                            phase = TurnipRuntimePhase.IDLE,
                            progress = null,
                            bytesRead = 0L,
                            totalBytes = -1L,
                            errorMessage = sanitizeError(e),
                        )
                    }
                }
            } finally {
                op.connection.set(null)
                releaseOperationIfCurrent(op.id)
            }
        }
        attachJob(op, job)
    }

    fun cancelDownload() {
        var connToDisconnect: HttpURLConnection? = null
        var jobToCancel: Job? = null
        synchronized(opLock) {
            val cur = _state.value
            if (cur.phase == TurnipRuntimePhase.IDLE || cur.phase == TurnipRuntimePhase.REMOVING) {
                return
            }
            val op = activeOp
            activeOp = null
            if (op != null) {
                op.cancelled.set(true)
                connToDisconnect = op.connection.getAndSet(null)
                jobToCancel = op.job
            }
            val status = readVaultStatusSafe()
            _state.value = cur.copy(
                installed = status.installed,
                installedVersion = if (status.installed) status.version else "",
                mesaVersion = if (status.installed) status.mesaVersion else "",
                installedBytes = if (status.installed) status.totalBytes else 0L,
                phase = TurnipRuntimePhase.IDLE,
                progress = null,
                bytesRead = 0L,
                totalBytes = -1L,
                errorMessage = null,
            )
        }
        val conn = connToDisconnect
        if (conn != null) {
            scope.launch(ioDispatcher) {
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
        jobToCancel?.cancel()
    }

    fun removeOfficialTurnip() {
        val op = tryStartOperation(TurnipRuntimePhase.REMOVING) ?: return
        val job = scope.launch {
            try {
                withContext(ioDispatcher) { vault.removeOfficialTurnip() }
                val status = withContext(ioDispatcher) { readVaultStatusSafe() }
                finishOperationIfCurrent(op.id) {
                    it.copy(
                        installed = status.installed,
                        installedVersion = if (status.installed) status.version else "",
                        mesaVersion = if (status.installed) status.mesaVersion else "",
                        installedBytes = if (status.installed) status.totalBytes else 0L,
                        availableVersion = null,
                        availableSizeBytes = null,
                        phase = TurnipRuntimePhase.IDLE,
                        progress = null,
                        bytesRead = 0L,
                        totalBytes = -1L,
                        upToDateChecked = false,
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                finishOperationIfCurrent(op.id) { it.copy(phase = TurnipRuntimePhase.IDLE, progress = null) }
                throw e
            } catch (e: Exception) {
                finishOperationIfCurrent(op.id) {
                    it.copy(
                        phase = TurnipRuntimePhase.IDLE,
                        progress = null,
                        errorMessage = sanitizeError(e),
                    )
                }
            } finally {
                releaseOperationIfCurrent(op.id)
            }
        }
        attachJob(op, job)
    }

    private fun tryStartOperation(target: TurnipRuntimePhase): OperationHandle? {
        synchronized(opLock) {
            val cur = _state.value
            if (cur.phase != TurnipRuntimePhase.IDLE) return null
            val op = OperationHandle(id = ++nextOpId)
            activeOp = op
            _state.value = cur.copy(
                phase = target,
                progress = null,
                bytesRead = 0L,
                totalBytes = -1L,
                errorMessage = null,
                upToDateChecked = if (target == TurnipRuntimePhase.REMOVING) false else cur.upToDateChecked,
            )
            return op
        }
    }

    private fun updateStateIfCurrent(
        opId: Long,
        transform: (TurnipRuntimeUiState) -> TurnipRuntimeUiState,
    ) {
        synchronized(opLock) {
            if (activeOp?.id != opId) return
            _state.value = transform(_state.value)
        }
    }

    private fun finishOperationIfCurrent(
        opId: Long,
        transform: (TurnipRuntimeUiState) -> TurnipRuntimeUiState,
    ) {
        synchronized(opLock) {
            if (activeOp?.id != opId) return
            activeOp = null
            _state.value = transform(_state.value)
        }
    }

    private fun resetAfterCancelIfCurrent(opId: Long) {
        val status = readVaultStatusSafe()
        finishOperationIfCurrent(opId) {
            it.copy(
                installed = status.installed,
                installedVersion = if (status.installed) status.version else "",
                mesaVersion = if (status.installed) status.mesaVersion else "",
                installedBytes = if (status.installed) status.totalBytes else 0L,
                phase = TurnipRuntimePhase.IDLE,
                progress = null,
                bytesRead = 0L,
                totalBytes = -1L,
                errorMessage = null,
            )
        }
    }

    private fun bindConnection(op: OperationHandle, conn: HttpURLConnection?) {
        op.connection.set(conn)
        if (conn != null && op.cancelled.get()) {
            if (op.connection.compareAndSet(conn, null)) {
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun attachJob(op: OperationHandle, job: Job) {
        val shouldCancel = synchronized(opLock) {
            if (activeOp?.id == op.id && !op.cancelled.get()) {
                op.job = job
                false
            } else {
                true
            }
        }
        if (shouldCancel) {
            job.cancel()
        }
    }

    private fun releaseOperationIfCurrent(opId: Long) {
        synchronized(opLock) {
            if (activeOp?.id == opId) {
                activeOp = null
            }
        }
    }

    private fun readVaultStatusSafe(): OfficialTurnipStatus =
        runCatching { vault.officialTurnipStatus() }.getOrElse { OfficialTurnipStatus(installed = false) }

    private fun sanitizeError(e: Throwable): String {
        val cleaned = e.message?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim().orEmpty()
        return if (cleaned.isEmpty()) e.javaClass.simpleName else cleaned.take(160)
    }
}
