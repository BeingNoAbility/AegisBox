package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Serialized single-threaded FIFO input & clipboard bridge for [DesktopSessionController].
 * Guarantees pointer clicks, key taps, modifier chords, IME text, and clipboard+Shift+Insert
 * paste operations execute strictly in FIFO enqueue order without interleaving or blocking Main.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class DesktopInputController(
    scope: CoroutineScope,
    private val displayHandleProvider: () -> Long,
    private val desktopStateProvider: () -> DesktopUiState,
    private val updateDesktop: ((DesktopUiState) -> DesktopUiState) -> Unit,
    private val onStatusBanner: (UiText) -> Unit,
    private val desktopInputDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    companion object {
        private const val XK_SHIFT_L = 0xFFE1
        private const val XK_INSERT = 0xFF63
    }

    private val inputQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch(desktopInputDispatcher) {
            for (op in inputQueue) {
                runCatching { op() }
            }
        }
    }

    fun sendPointerAbsolute(x: Int, y: Int) {
        val st = desktopStateProvider()
        val cx = x.coerceIn(0, (st.desktopWidth - 1).coerceAtLeast(0))
        val cy = y.coerceIn(0, (st.desktopHeight - 1).coerceAtLeast(0))
        updateDesktop { it.copy(pointerX = cx, pointerY = cy) }
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { NativeDisplayBridge.nativeSendPointerMove(h, cx, cy) }
        }
    }

    fun sendPointerRelative(dx: Float, dy: Float) {
        val st = desktopStateProvider()
        sendPointerAbsolute(
            (st.pointerX + (dx * 1.4f).toInt()).coerceIn(0, (st.desktopWidth - 1).coerceAtLeast(0)),
            (st.pointerY + (dy * 1.4f).toInt()).coerceIn(0, (st.desktopHeight - 1).coerceAtLeast(0)),
        )
    }

    fun sendPointerButton(button: Int, pressed: Boolean) {
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { NativeDisplayBridge.nativeSendPointerButton(h, button, pressed) }
        }
    }

    fun sendPointerClick(button: Int) {
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            NativeDisplayBridge.nativeSendPointerButton(h, button, true)
            delay(25L)
            NativeDisplayBridge.nativeSendPointerButton(h, button, false)
        }
    }

    fun sendX11KeySym(keysym: Int, pressed: Boolean) {
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { NativeDisplayBridge.nativeSendKeyEvent(h, keysym, pressed, true) }
        }
    }

    fun tapX11KeySym(keysym: Int) {
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            NativeDisplayBridge.nativeSendKeyEvent(h, keysym, true, true)
            delay(20L)
            NativeDisplayBridge.nativeSendKeyEvent(h, keysym, false, true)
        }
    }

    fun tapX11Chord(modifierKeySym: Int, keySym: Int) {
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            NativeDisplayBridge.nativeSendKeyEvent(h, modifierKeySym, true, true)
            delay(20L)
            NativeDisplayBridge.nativeSendKeyEvent(h, keySym, true, true)
            delay(25L)
            NativeDisplayBridge.nativeSendKeyEvent(h, keySym, false, true)
            delay(20L)
            NativeDisplayBridge.nativeSendKeyEvent(h, modifierKeySym, false, true)
        }
    }

    fun sendDesktopText(text: String) {
        if (text.isEmpty()) return
        val codePoints = text.codePoints().toArray()
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            for (cp in codePoints) {
                val sym = NativeDisplayBridge.codePointToX11KeySym(cp) ?: continue
                NativeDisplayBridge.nativeSendKeyEvent(h, sym, true, true)
                delay(10L)
                NativeDisplayBridge.nativeSendKeyEvent(h, sym, false, true)
                delay(10L)
            }
        }
    }

    /**
     * Sync Android clipboard text directly into X11 `CLIPBOARD` + `PRIMARY` on [desktopInputDispatcher]
     * so native `Ctrl+Shift+V` / `Edit -> Paste` works inside Linux apps immediately.
     */
    fun syncDesktopClipboard(text: String): Boolean {
        val h = displayHandleProvider()
        if (h == 0L || text.isEmpty()) return false
        if (text.toByteArray(Charsets.UTF_8).size > NativeDisplayBridge.MAX_CLIPBOARD_BYTES) return false
        inputQueue.trySend {
            val activeHandle = displayHandleProvider()
            if (activeHandle != 0L) {
                NativeDisplayBridge.setClipboardText(activeHandle, text)
            }
        }
        return true
    }

    /**
     * Sync Android clipboard to X11 clipboard and trigger a single serialized `Shift+Insert`
     * chord (works for UTF-8, multiline, and large pastes without slow per-key XTEST typing).
     */
    fun pasteClipboardToDesktop(text: String) {
        if (text.isBlank()) {
            onStatusBanner(UiText.Res(R.string.desktop_clipboard_empty))
            return
        }
        if (displayHandleProvider() == 0L) {
            onStatusBanner(UiText.Res(R.string.desktop_clipboard_failed))
            return
        }
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) {
                onStatusBanner(UiText.Res(R.string.desktop_clipboard_failed))
                return@trySend
            }
            val synced = NativeDisplayBridge.setClipboardText(h, text)
            if (!synced) {
                onStatusBanner(UiText.Res(R.string.desktop_clipboard_failed))
                return@trySend
            }
            delay(80L)
            NativeDisplayBridge.nativeSendKeyEvent(h, XK_SHIFT_L, true, true)
            delay(20L)
            NativeDisplayBridge.nativeSendKeyEvent(h, XK_INSERT, true, true)
            delay(25L)
            NativeDisplayBridge.nativeSendKeyEvent(h, XK_INSERT, false, true)
            delay(20L)
            NativeDisplayBridge.nativeSendKeyEvent(h, XK_SHIFT_L, false, true)
            onStatusBanner(UiText.Res(R.string.desktop_clipboard_pasted))
        }
    }
}
