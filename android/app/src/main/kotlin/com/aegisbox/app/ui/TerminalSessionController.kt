package com.aegisbox.app.ui

import com.aegisbox.app.core.DaemonGateway
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.PtyHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Owns interactive PTY session lifecycle and emits the unmodified raw byte stream via
 * [terminalBytes] (NO destructive ANSI stripping on the raw stream — ready for Phase 3 `termlib`).
 * Also maintains a temporary plain-text line buffer mirror for legacy `AegisScreens.kt`.
 */
class TerminalSessionController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val onOpenWorkspaceTerminal: () -> Unit,
    private val onStateChanged: (activePtyId: Int?, logUpdate: (String) -> String) -> Unit,
) {
    private val _terminalBytes = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    val terminalBytes: SharedFlow<ByteArray> = _terminalBytes.asSharedFlow()

    @Volatile
    private var activePty: PtyHandle? = null

    @Volatile
    var activePtyInstanceId: Int? = null
        private set

    // Temporary ANSI strip ONLY for legacy plain-Text TerminalTab in Phase 1 (raw bytes flow unmodified!)
    private val legacyAnsiRegex = Regex("\u001B\\[[;?0-9]*[a-zA-Z]")

    fun attachTerminal(id: Int, cols: Int = 80, rows: Int = 24) {
        scope.launch(Dispatchers.IO) {
            closePty()
            val uidLabel = liveStatusesProvider()[id]?.laneAUid ?: (60000 + id)
            activePtyInstanceId = id
            onOpenWorkspaceTerminal()
            onStateChanged(id) {
                "[AegisBox] Attaching terminal session (#$id, UID $uidLabel)...\n"
            }
            try {
                val session = daemon.openPty(
                    id = id,
                    cols = cols,
                    rows = rows,
                    onOutputBytes = { rawBytes ->
                        // Emit unmodified raw bytes directly for VT100 terminal emulators!
                        _terminalBytes.tryEmit(rawBytes)
                        val chunk = String(rawBytes, Charsets.UTF_8)
                        val cleaned = legacyAnsiRegex.replace(chunk, "").replace("\r", "")
                        onStateChanged(activePtyInstanceId) { prev ->
                            val combined = prev + cleaned
                            if (combined.length > 24000) combined.takeLast(20000) else combined
                        }
                    },
                    onExit = { code ->
                        activePtyInstanceId = null
                        onStateChanged(null) { prev ->
                            prev + "\n[PTY exited with code $code]\n"
                        }
                    },
                )
                activePty = session
            } catch (e: Exception) {
                activePtyInstanceId = null
                onStateChanged(null) { prev ->
                    prev + "[PTY attach error: ${e.message}]\n"
                }
            }
        }
    }

    fun sendTerminalBytes(text: String) {
        sendRawTerminalBytes(text.toByteArray(Charsets.UTF_8))
    }

    fun sendRawTerminalBytes(bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            activePty?.sendInput(bytes)
        }
    }

    fun resizeTerminal(cols: Int, rows: Int) {
        scope.launch(Dispatchers.IO) {
            activePty?.resize(cols, rows)
        }
    }

    fun clearTerminal() {
        onStateChanged(activePtyInstanceId) { "" }
    }

    fun closePty() {
        activePty?.close()
        activePty = null
        activePtyInstanceId = null
        onStateChanged(null) { it }
    }

    fun detachHandleForCleanup(): PtyHandle? {
        val pty = activePty
        activePty = null
        activePtyInstanceId = null
        return pty
    }
}
