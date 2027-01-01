package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import io.github.beingnoability.aegisbox.ui.workspace.ViewportTransform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Serialized single-threaded FIFO input & clipboard bridge for [DesktopSessionController].
 * Guarantees pointer clicks, key taps, atomic modifier chords/clicks/scrolls, IME text, and
 * clipboard+Shift+Insert paste operations execute strictly in FIFO enqueue order without
 * interleaving, stuck X11 modifiers, or blocking the Main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class DesktopInputController(
    scope: CoroutineScope,
    private val displayHandleProvider: () -> Long,
    private val desktopStateProvider: () -> DesktopUiState,
    private val updateDesktop: ((DesktopUiState) -> DesktopUiState) -> Unit,
    private val onStatusBanner: (UiText) -> Unit,
    private val desktopInputDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val sendPointerMoveFn: (Long, Int, Int) -> Unit = { h, x, y -> NativeDisplayBridge.nativeSendPointerMove(h, x, y) },
    private val sendPointerButtonFn: (Long, Int, Boolean) -> Unit = { h, b, p -> NativeDisplayBridge.nativeSendPointerButton(h, b, p) },
    private val sendKeyEventFn: (Long, Int, Boolean, Boolean) -> Unit = { h, c, p, k -> NativeDisplayBridge.nativeSendKeyEvent(h, c, p, k) },
    private val setClipboardFn: (Long, String) -> Boolean = { h, t -> NativeDisplayBridge.setClipboardText(h, t) },
    private val onManualPasteRecorded: (String) -> Unit = {},
    private val setClipboardSyncFn: (Long, Boolean) -> Boolean = { h, en -> NativeDisplayBridge.setClipboardSyncEnabled(h, en) },
    private val sendSmoothScrollFn: (Long, Int, Int) -> Unit = { h, dx, dy -> NativeDisplayBridge.nativeSendSmoothScroll(h, dx, dy) },
    private val sendTouchEventFn: (Long, Int, Int, Int, Int) -> Unit = { h, id, p, x, y -> NativeDisplayBridge.nativeSendTouchEvent(h, id, p, x, y) },
    private val sendStylusEventFn: (Long, Int, Int, Int, Int, Int, Int, Int) -> Unit = { h, f, pr, tx, ty, r, x, y ->
        NativeDisplayBridge.nativeSendStylusEvent(h, f, pr, tx, ty, r, x, y)
    },
    private val onViewportChanged: (DesktopViewportState) -> Unit = {},
) {
    companion object {
        private const val XK_SHIFT_L = 0xFFE1
        private const val XK_INSERT = 0xFF63
        private const val MOD_SETTLE_DELAY_MS = 12L
        private const val KEY_HOLD_DELAY_MS = 20L
        private const val CLICK_HOLD_DELAY_MS = 25L
        private const val SCROLL_HOLD_DELAY_MS = 15L
    }

    private val inputQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val fracLock = Any()
    private var fracX: Float = 0f
    private var fracY: Float = 0f
    @Volatile
    private var lastStylusTipDown: Boolean = false

    init {
        scope.launch(desktopInputDispatcher) {
            for (op in inputQueue) {
                try {
                    op()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun resetFractionalRemainder() {
        synchronized(fracLock) {
            fracX = 0f
            fracY = 0f
        }
    }

    fun sendPointerAbsolute(x: Int, y: Int) {
        resetFractionalRemainder()
        dispatchPointerAbsolute(x, y)
    }

    /**
     * Synchronizes X11 cursor position and Kotlin [DesktopUiState] pointer state to `(x, y)`
     * immediately after presenter attach/reconnect/resize before the user's first touch.
     */
    fun syncPointerAbsolute(x: Int, y: Int) = sendPointerAbsolute(x, y)

    /**
     * Mirrors ground-truth Xorg cursor coordinates (`CURSOR_POS`, e.g. hardware evdev mouse grab)
     * into [DesktopUiState] WITHOUT echoing `nativeSendPointerMove`, and edge-pans zoomed viewports.
     */
    fun syncRemoteCursorPosition(x: Int, y: Int) {
        resetFractionalRemainder()
        var edgePannedViewport: DesktopViewportState? = null
        updateDesktop { st ->
            edgePannedViewport = null
            val cx = x.coerceIn(0, (st.desktopWidth - 1).coerceAtLeast(0))
            val cy = y.coerceIn(0, (st.desktopHeight - 1).coerceAtLeast(0))
            val posChanged = st.pointerX != cx || st.pointerY != cy
            var nextVp = st.viewportState
            if (st.viewportState.isZoomed && st.surfaceViewWidth > 0 && st.surfaceViewHeight > 0) {
                val (epx, epy) = ViewportTransform.computeEdgePanDelta(
                    cx, cy, st.desktopWidth, st.desktopHeight,
                    st.surfaceViewWidth, st.surfaceViewHeight, st.viewportState,
                )
                if (epx != 0f || epy != 0f) {
                    nextVp = ViewportTransform.applyPanDelta(
                        st.viewportState, epx, epy, st.desktopWidth, st.desktopHeight,
                        st.surfaceViewWidth, st.surfaceViewHeight,
                    )
                    if (nextVp != st.viewportState) edgePannedViewport = nextVp
                }
            }
            if (!posChanged && nextVp == st.viewportState) {
                st
            } else {
                st.copy(pointerX = cx, pointerY = cy, viewportState = nextVp)
            }
        }
        edgePannedViewport?.let(onViewportChanged)
    }

    private fun dispatchPointerAbsolute(x: Int, y: Int) {
        val st = desktopStateProvider()
        val cx = x.coerceIn(0, (st.desktopWidth - 1).coerceAtLeast(0))
        val cy = y.coerceIn(0, (st.desktopHeight - 1).coerceAtLeast(0))
        updateDesktop { it.copy(pointerX = cx, pointerY = cy) }
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { sendPointerMoveFn(h, cx, cy) }
        }
    }

    /** Legacy trackpad relative movement with fixed 1.4x gain (used by external monitor pad). */
    fun sendPointerRelative(dx: Float, dy: Float) {
        sendPointerMoveExact(dx * 1.4f, dy * 1.4f)
    }

    /**
     * Exact pre-accelerated relative pointer movement from [DesktopGestureEngine] with sub-pixel
     * remainder accumulation so slow `0.6x` pixel-accurate aiming never stalls on integer truncation.
     */
    fun sendPointerMoveExact(dx: Float, dy: Float) {
        if (!dx.isFinite() || !dy.isFinite()) return
        val (stepX, stepY) = synchronized(fracLock) {
            fracX += dx
            fracY += dy
            val ix = fracX.toInt()
            val iy = fracY.toInt()
            fracX -= ix
            fracY -= iy
            ix to iy
        }
        if (stepX == 0 && stepY == 0) return
        val st = desktopStateProvider()
        dispatchPointerAbsolute(st.pointerX + stepX, st.pointerY + stepY)
    }

    fun sendPointerButton(button: Int, pressed: Boolean) {
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { sendPointerButtonFn(h, button, pressed) }
        }
    }

    fun sendPointerClick(button: Int) {
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            sendPointerButtonFn(h, button, true)
            delay(CLICK_HOLD_DELAY_MS)
            sendPointerButtonFn(h, button, false)
        }
    }

    private fun clampFp16Coord(coordFp16: Int, dimensionPx: Int): Int {
        val maxFp16 = (dimensionPx - 1).coerceIn(0, 32767) shl 16
        return coordFp16.coerceIn(0, maxFp16)
    }

    private fun syncUiPointerFromFp16(cxFp16: Int, cyFp16: Int) {
        val px = cxFp16 ushr 16
        val py = cyFp16 ushr 16
        resetFractionalRemainder()
        updateDesktop { st ->
            if (st.pointerX == px && st.pointerY == py) st else st.copy(pointerX = px, pointerY = py)
        }
    }

    /** Enqueues high-resolution smooth scroll deltas (scaled by 1000 per wheel notch) into [inputQueue]. */
    fun sendSmoothScroll(dx1000: Int, dy1000: Int) {
        if (dx1000 == 0 && dy1000 == 0) return
        if (displayHandleProvider() == 0L) return
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h != 0L) sendSmoothScrollFn(h, dx1000, dy1000)
        }
    }

    /** Enqueues a native XI2 multi-touch event with clamped 16.16 fixed-point desktop coordinates. */
    fun sendTouchEvent(touchId: Int, phase: Int, xFp16: Int, yFp16: Int) {
        if (displayHandleProvider() == 0L) return
        val st = desktopStateProvider()
        val cx = clampFp16Coord(xFp16, st.desktopWidth)
        val cy = clampFp16Coord(yFp16, st.desktopHeight)
        if (phase == NativeDisplayBridge.TOUCH_PHASE_BEGIN || phase == NativeDisplayBridge.TOUCH_PHASE_END) {
            syncUiPointerFromFp16(cx, cy)
        }
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h != 0L) sendTouchEventFn(h, touchId, phase, cx, cy)
        }
    }

    /** Enqueues an atomic cancel-all XI2 touch event to clear all active touch grabs. */
    fun sendTouchCancelAll() {
        if (displayHandleProvider() == 0L) return
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h != 0L) sendTouchEventFn(h, 0, NativeDisplayBridge.TOUCH_PHASE_CANCEL_ALL, 0, 0)
        }
    }

    /** Enqueues a native XI2 stylus event with clamped desktop coordinates, pressure, tilt, and rotation. */
    fun sendStylusEvent(
        flags: Int,
        pressure: Int,
        tiltX: Int,
        tiltY: Int,
        rotation: Int,
        xFp16: Int,
        yFp16: Int,
    ) {
        if (displayHandleProvider() == 0L) return
        val st = desktopStateProvider()
        val cx = clampFp16Coord(xFp16, st.desktopWidth)
        val cy = clampFp16Coord(yFp16, st.desktopHeight)
        val inRange = (flags and NativeDisplayBridge.STYLUS_FLAG_IN_RANGE) != 0
        val tipDown = inRange && (flags and NativeDisplayBridge.STYLUS_FLAG_TIP) != 0
        val prevTipDown = lastStylusTipDown
        lastStylusTipDown = tipDown
        if (inRange && tipDown != prevTipDown) {
            syncUiPointerFromFp16(cx, cy)
        }
        val safePressure = pressure.coerceIn(0, 65535)
        val safeTiltX = tiltX.coerceIn(-64, 63)
        val safeTiltY = tiltY.coerceIn(-64, 63)
        val safeRotation = rotation.coerceIn(-900, 899)
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h != 0L) sendStylusEventFn(h, flags, safePressure, safeTiltX, safeTiltY, safeRotation, cx, cy)
        }
    }

    /**
     * Atomically executes `Mods DOWN (12ms each) -> Main DOWN (20ms) -> Main UP -> Mods UP (reverse)`
     * inside the single-threaded FIFO queue so X11 modifiers can NEVER get stuck.
     */
    fun sendAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) {
        val mods = modifierKeySyms.distinct()
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            for (mod in mods) {
                sendKeyEventFn(h, mod, true, true)
                delay(MOD_SETTLE_DELAY_MS)
            }
            sendKeyEventFn(h, mainKeySym, true, true)
            delay(KEY_HOLD_DELAY_MS)
            sendKeyEventFn(h, mainKeySym, false, true)
            for (mod in mods.asReversed()) {
                delay(MOD_SETTLE_DELAY_MS)
                sendKeyEventFn(h, mod, false, true)
            }
        }
    }

    /** Atomically executes `Mods DOWN -> Pointer Click -> Mods UP` (e.g. `Ctrl+Click` / `Shift+Click`). */
    fun sendAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) {
        val mods = modifierKeySyms.distinct()
        if (mods.isEmpty()) {
            sendPointerClick(button)
            return
        }
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            for (mod in mods) {
                sendKeyEventFn(h, mod, true, true)
                delay(MOD_SETTLE_DELAY_MS)
            }
            sendPointerButtonFn(h, button, true)
            delay(CLICK_HOLD_DELAY_MS)
            sendPointerButtonFn(h, button, false)
            for (mod in mods.asReversed()) {
                delay(MOD_SETTLE_DELAY_MS)
                sendKeyEventFn(h, mod, false, true)
            }
        }
    }

    /** Atomically executes `Mods DOWN -> Scroll Wheel -> Mods UP` (e.g. `Ctrl+Scroll` browser zoom). */
    fun sendAtomicScroll(modifierKeySyms: List<Int>, button: Int) {
        val mods = modifierKeySyms.distinct()
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            for (mod in mods) {
                sendKeyEventFn(h, mod, true, true)
                delay(MOD_SETTLE_DELAY_MS)
            }
            sendPointerButtonFn(h, button, true)
            delay(SCROLL_HOLD_DELAY_MS)
            sendPointerButtonFn(h, button, false)
            for (mod in mods.asReversed()) {
                delay(MOD_SETTLE_DELAY_MS)
                sendKeyEventFn(h, mod, false, true)
            }
        }
    }

    fun sendX11KeySym(keysym: Int, pressed: Boolean) {
        val h = displayHandleProvider()
        if (h != 0L) {
            inputQueue.trySend { sendKeyEventFn(h, keysym, pressed, true) }
        }
    }

    fun tapX11KeySym(keysym: Int) = sendAtomicChord(emptyList(), keysym)

    fun tapX11Chord(modifierKeySym: Int, keySym: Int) = sendAtomicChord(listOf(modifierKeySym), keySym)

    fun sendDesktopText(text: String) {
        if (text.isEmpty()) return
        val codePoints = text.codePoints().toArray()
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h == 0L) return@trySend
            for (cp in codePoints) {
                val sym = NativeDisplayBridge.codePointToX11KeySym(cp) ?: continue
                sendKeyEventFn(h, sym, true, true)
                delay(10L)
                sendKeyEventFn(h, sym, false, true)
                delay(10L)
            }
        }
    }

    /**
     * Serializes `SET_CLIPBOARD_SYNC` (`0x14`) onto the single-threaded FIFO [inputQueue] and
     * evaluates [isActiveProvider] live at execution time so rapid focus changes and presenter
     * reconnects can never reorder out of order.
     */
    fun enqueueClipboardSyncState(isActiveProvider: () -> Boolean) {
        inputQueue.trySend {
            val h = displayHandleProvider()
            if (h != 0L) {
                val ignored = setClipboardSyncFn(h, isActiveProvider())
                if (ignored) Unit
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
                val ignored = setClipboardFn(activeHandle, text)
                if (ignored) Unit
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
            if (text.toByteArray(Charsets.UTF_8).size > NativeDisplayBridge.MAX_CLIPBOARD_BYTES) {
                onStatusBanner(UiText.Res(R.string.desktop_clipboard_failed))
                return@trySend
            }
            onManualPasteRecorded(text)
            val synced = setClipboardFn(h, text)
            if (!synced) {
                onStatusBanner(UiText.Res(R.string.desktop_clipboard_failed))
                return@trySend
            }
            delay(80L)
            sendKeyEventFn(h, XK_SHIFT_L, true, true)
            delay(MOD_SETTLE_DELAY_MS)
            sendKeyEventFn(h, XK_INSERT, true, true)
            delay(KEY_HOLD_DELAY_MS)
            sendKeyEventFn(h, XK_INSERT, false, true)
            delay(MOD_SETTLE_DELAY_MS)
            sendKeyEventFn(h, XK_SHIFT_L, false, true)
            onStatusBanner(UiText.Res(R.string.desktop_clipboard_pasted))
        }
    }
}
