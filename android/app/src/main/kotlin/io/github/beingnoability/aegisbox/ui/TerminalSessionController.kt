package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.PtyHandle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tagged unmodified raw byte chunk emitted by a live PTY session for VT100/xterm emulators.
 */
data class PtyChunk(
    val instanceId: Int,
    val bytes: ByteArray,
    val seq: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PtyChunk) return false
        return instanceId == other.instanceId && seq == other.seq && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = instanceId
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + seq.hashCode()
        return result
    }
}

/**
 * Owns multi-session interactive PTY lifecycles across Linux hosts and OCI containers.
 * Streams 100% unmodified raw VT100/xterm bytes via [terminalChunks], preserves a bounded
 * 32 KiB per-session raw byte replay buffer, and routes ALL input/resize calls through a
 * single-threaded strict FIFO dispatcher so rapid typing can never arrive out of order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val onOpenWorkspaceTerminal: () -> Unit,
    private val onActiveSessionChanged: (activePtyId: Int?) -> Unit,
    private val ptyInputDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val pageSizeProvider: () -> Long = { 4096L },
    private val stringResolver: (Int) -> String = { "" },
    private val formatStringResolver: (Int, Array<out Any>) -> String = { resId, args ->
        when (resId) {
            R.string.terminal_connecting_banner -> "[AegisBox] ${args.getOrNull(0)} (UID ${args.getOrNull(1)})"
            else -> ""
        }
    },
) {
    companion object {
        private const val REPLAY_CAPACITY_BYTES = 32 * 1024
        private const val REPLAY_TRIM_TO_BYTES = 24 * 1024
    }

    private class SessionEntry(
        val id: Int,
        @Volatile var handle: PtyHandle? = null,
        @Volatile var cols: Int = 80,
        @Volatile var rows: Int = 24,
    ) {
        private val lock = Any()
        private val replay = ByteArrayOutputStream(4096)
        private var lastSeq: Long = 0L

        fun appendReplayAndEmit(
            data: ByteArray,
            seqGenerator: AtomicLong,
            emit: (PtyChunk) -> Unit,
        ) {
            if (data.isEmpty()) return
            synchronized(lock) {
                val seq = seqGenerator.incrementAndGet()
                replay.write(data)
                if (replay.size() > REPLAY_CAPACITY_BYTES) {
                    val all = replay.toByteArray()
                    val keep = all.copyOfRange(all.size - REPLAY_TRIM_TO_BYTES, all.size)
                    replay.reset()
                    replay.write(keep)
                }
                lastSeq = seq
                emit(PtyChunk(id, data, seq))
            }
        }

        fun snapshotReplayWithSeq(): Pair<Long, ByteArray> =
            synchronized(lock) { lastSeq to replay.toByteArray() }

        fun clearReplay() = synchronized(lock) { replay.reset() }
    }

    private val entries = ConcurrentHashMap<Int, SessionEntry>()
    private val chunkSeq = AtomicLong(0L)
    private val ptyInputQueue = Channel<() -> Unit>(Channel.UNLIMITED)

    private val _sessions = MutableStateFlow<List<Int>>(emptyList())
    val sessions: StateFlow<List<Int>> = _sessions.asStateFlow()

    private val _terminalChunks = MutableSharedFlow<PtyChunk>(replay = 0, extraBufferCapacity = 512)
    val terminalChunks: SharedFlow<PtyChunk> = _terminalChunks.asSharedFlow()

    private val _terminalBytes = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    val terminalBytes: SharedFlow<ByteArray> = _terminalBytes.asSharedFlow()

    @Volatile
    var activePtyInstanceId: Int? = null
        private set

    init {
        scope.launch(ptyInputDispatcher) {
            for (op in ptyInputQueue) {
                runCatching { op() }
            }
        }
    }

    fun replaySnapshotWithSeq(instanceId: Int): Pair<Long, ByteArray> =
        entries[instanceId]?.snapshotReplayWithSeq() ?: (0L to ByteArray(0))

    fun replayBytesFor(instanceId: Int): ByteArray =
        replaySnapshotWithSeq(instanceId).second

    fun hasOpenSession(instanceId: Int): Boolean =
        entries[instanceId]?.handle != null

    fun attachTerminal(id: Int, cols: Int = 80, rows: Int = 24, forceReconnect: Boolean = false) {
        val existing = entries[id]
        if (!forceReconnect && existing?.handle != null) {
            setActiveSession(id)
            onOpenWorkspaceTerminal()
            return
        }

        scope.launch(Dispatchers.IO) {
            if (forceReconnect) {
                entries.remove(id)?.handle?.close()
            }
            val live = liveStatusesProvider()[id]
            val uidLabel = live?.laneAUid ?: (60000 + id)
            val hostLabel = live?.name?.takeIf { it.isNotBlank() } ?: "linux-$id"
            val entry = SessionEntry(id = id, cols = cols.coerceIn(20, 400), rows = rows.coerceIn(8, 200))
            entries[id] = entry
            publishSessionList()
            setActiveSession(id)
            onOpenWorkspaceTerminal()

            val bannerText = formatStringResolver(
                R.string.terminal_connecting_banner,
                arrayOf<Any>(hostLabel, uidLabel),
            ).trim().ifBlank { "[$hostLabel] UID $uidLabel" }
            val banner = "\u001B[36m$bannerText\u001B[0m\r\n"
                .toByteArray(Charsets.UTF_8)
            emitOutput(entry, banner)

            try {
                val handle = daemon.openPty(
                    id = id,
                    cols = entry.cols,
                    rows = entry.rows,
                    onOutputBytes = { rawBytes -> emitOutput(entry, rawBytes) },
                    onExit = { code ->
                        val exitLine = "\r\n\u001B[33m[Session '$hostLabel' exited (code $code)]\u001B[0m\r\n"
                        val hintLine = if (code == 139) {
                            val hintResId = if (pageSizeProvider() >= 16384L) {
                                R.string.desktop_error_exit_139_16kb
                            } else {
                                R.string.desktop_error_exit_139_sigsegv
                            }
                            stringResolver(hintResId)
                                .trim()
                                .takeIf { it.isNotEmpty() }
                                ?.let { "\u001B[31m$it\u001B[0m\r\n" }
                                .orEmpty()
                        } else {
                            ""
                        }
                        emitOutput(entry, (exitLine + hintLine).toByteArray(Charsets.UTF_8))
                        if (entries[id] === entry) {
                            entry.handle = null
                            publishSessionList()
                        }
                    },
                )
                if (entries[id] === entry) {
                    entry.handle = handle
                    publishSessionList()
                } else {
                    runCatching { handle.close() }
                }
            } catch (e: Exception) {
                val errMsg = "\u001B[31m[PTY attach error: ${e.message}]\u001B[0m\r\n"
                    .toByteArray(Charsets.UTF_8)
                emitOutput(entry, errMsg)
                if (entries[id] === entry) {
                    entry.handle = null
                    publishSessionList()
                }
            }
        }
    }

    fun sendTerminalBytes(text: String, instanceId: Int? = activePtyInstanceId) {
        sendRawTerminalBytes(text.toByteArray(Charsets.UTF_8), instanceId)
    }

    fun sendRawTerminalBytes(bytes: ByteArray, instanceId: Int? = activePtyInstanceId) {
        if (bytes.isEmpty()) return
        val targetId = instanceId ?: return
        val handle = entries[targetId]?.handle ?: return
        val payload = bytes.copyOf()
        ptyInputQueue.trySend { handle.sendInput(payload) }
    }

    fun resizeTerminal(id: Int, cols: Int, rows: Int) {
        val safeCols = cols.coerceIn(20, 400)
        val safeRows = rows.coerceIn(8, 200)
        val entry = entries[id] ?: return
        if (entry.cols == safeCols && entry.rows == safeRows) return
        entry.cols = safeCols
        entry.rows = safeRows
        val handle = entry.handle ?: return
        ptyInputQueue.trySend { handle.resize(safeCols, safeRows) }
    }

    fun resizeTerminal(cols: Int, rows: Int) {
        val targetId = activePtyInstanceId ?: return
        resizeTerminal(targetId, cols, rows)
    }

    /** Sends 1-byte `PTY_MSG_RESET_TTY (0x04)` through strict FIFO queue to restore sane termios ECHO/ICANON. */
    fun resetTerminalTty(instanceId: Int? = activePtyInstanceId): Boolean {
        val targetId = instanceId ?: return false
        val handle = entries[targetId]?.handle ?: return false
        ptyInputQueue.trySend { handle.resetTty() }
        return true
    }

    fun clearTerminal(id: Int? = activePtyInstanceId) {
        val targetId = id ?: return
        entries[targetId]?.clearReplay()
    }

    fun closePty(id: Int) {
        val removed = entries.remove(id)
        runCatching { removed?.handle?.close() }
        publishSessionList()
        if (activePtyInstanceId == id) {
            val fallback = entries.keys.sorted().firstOrNull()
            setActiveSession(fallback)
        }
    }

    fun closeAllPtys() {
        val snapshot = entries.values.toList()
        entries.clear()
        snapshot.forEach { runCatching { it.handle?.close() } }
        publishSessionList()
        setActiveSession(null)
    }

    fun closePty() {
        val target = activePtyInstanceId
        if (target != null) closePty(target) else closeAllPtys()
    }

    fun detachAllHandlesForCleanup(): List<PtyHandle> {
        val handles = entries.values.mapNotNull { it.handle }
        entries.clear()
        _sessions.value = emptyList()
        activePtyInstanceId = null
        return handles
    }

    private fun emitOutput(entry: SessionEntry, bytes: ByteArray) {
        entry.appendReplayAndEmit(bytes, chunkSeq) { chunk ->
            _terminalChunks.tryEmit(chunk)
        }
        if (activePtyInstanceId == entry.id) {
            _terminalBytes.tryEmit(bytes)
        }
    }

    private fun setActiveSession(id: Int?) {
        activePtyInstanceId = id
        onActiveSessionChanged(id)
    }

    private fun publishSessionList() {
        _sessions.value = entries.keys.sorted()
    }
}
