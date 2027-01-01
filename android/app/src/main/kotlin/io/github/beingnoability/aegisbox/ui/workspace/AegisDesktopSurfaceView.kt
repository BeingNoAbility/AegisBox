package io.github.beingnoability.aegisbox.ui.workspace

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets as AndroidWindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge

/**
 * Custom [SurfaceView] providing native Android Direct IME (CJK Pinyin composing buffered locally,
 * emitting X11 events only on `commitText`), hardware keyboard forwarding, dual-mode touch
 * gestures via [DesktopGestureEngine], peripheral mouse/stylus pass-through, and HWC Edge-Pan.
 */
internal class AegisDesktopSurfaceView(
    context: Context,
    private val keySymResolver: (KeyEvent) -> Int? = NativeDisplayBridge::androidKeyToX11KeySym,
) : SurfaceView(context) {

    interface Callbacks {
        fun onSurfaceReady(surface: Surface, width: Int, height: Int)
        fun onSurfaceResized(width: Int, height: Int, imeVisible: Boolean)
        fun onSurfaceDestroyed(surface: Surface)
        fun onPointerAbsolute(x: Int, y: Int)
        fun onPointerMoveExact(dx: Float, dy: Float)
        fun onPointerButton(button: Int, pressed: Boolean)
        fun onAtomicPointerClick(modifierKeySyms: List<Int>, button: Int)
        fun onAtomicScroll(modifierKeySyms: List<Int>, button: Int)
        fun onSmoothScroll(dx1000: Int, dy1000: Int) {}
        fun onTouchEvent(touchId: Int, phase: Int, xFp16: Int, yFp16: Int) {}
        fun onTouchCancelAll() {}
        fun onStylusEvent(flags: Int, pressure: Int, tiltX: Int, tiltY: Int, rotation: Int, xFp16: Int, yFp16: Int) {}
        fun onAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int)
        fun onRawKeySym(keySym: Int, pressed: Boolean)
        fun onSendText(text: String)
        fun onViewportChange(next: DesktopViewportState)
        fun onLongPressFeedback(screenX: Float, screenY: Float)
        fun onGestureStrokeStart() {}
        fun onSummonHud() {}
        fun getModifiers(): ExtraKeyModifiers
        fun onConsumeLatchedModifiers()
        fun getPointerPos(): Pair<Int, Int>
    }

    var callbacks: Callbacks? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureEngine = DesktopGestureEngine(resources.displayMetrics.density)
    private val composingEditable: Editable = Editable.Factory.getInstance().newEditable("")
    private val atomicallyConsumedKeyCodes = HashSet<Int>()
    private val activeRawKeySyms = HashMap<Int, Int>()
    private val activePeripheralButtons = HashSet<Int>()
    private var stylusInRange = false
    private var lastStylusXFp16 = 0; private var lastStylusYFp16 = 0

    private var surfaceAttached = false; private var imeVisible = false; private var hideSystemCursor = false
    private var desktopW = 1280; private var desktopH = 720
    private var viewportState = DesktopViewportState()
    private var longPressScheduled = false; private var expectedLongPressAtMs = 0L
    private var expectedDeferredTapAtMs = 0L
    private var touchCoalesceScheduled = false; private var expectedTouchCoalesceAtMs = 0L
    private var flingScheduled = false; private var lastFlingFrameMs = 0L

    private val longPressRunnable = Runnable {
        longPressScheduled = false
        dispatchGestureActions(gestureEngine.onLongPressTimeout(maxOf(SystemClock.uptimeMillis(), expectedLongPressAtMs)))
    }

    private val deferredTapRunnable = Runnable {
        dispatchGestureActions(gestureEngine.onDeferredTapTimeout(maxOf(SystemClock.uptimeMillis(), expectedDeferredTapAtMs)))
    }

    private val touchCoalesceRunnable = Runnable {
        touchCoalesceScheduled = false
        val now = maxOf(SystemClock.uptimeMillis(), expectedTouchCoalesceAtMs)
        dispatchGestureActions(gestureEngine.onTouchCoalesceTimeout(now))
        syncTouchCoalesceTimer(now)
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            flingScheduled = false
            if (!gestureEngine.hasActiveFling) return
            val now = SystemClock.uptimeMillis()
            val dt = if (lastFlingFrameMs > 0L) (now - lastFlingFrameMs).coerceIn(1L, 64L) else 16L
            lastFlingFrameMs = now
            dispatchGestureActions(gestureEngine.onFlingTick(dt))
            if (gestureEngine.hasActiveFling) { flingScheduled = true; postOnAnimation(this) }
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true

        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceAttached = false
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                if (w <= 0 || h <= 0) return
                gestureEngine.updateViewport(desktopW, desktopH, w, h, viewportState)
                val liveImeVisible = imeVisible ||
                    (rootWindowInsets?.isVisible(AndroidWindowInsets.Type.ime()) == true)
                if (!surfaceAttached) {
                    surfaceAttached = true
                    callbacks?.onSurfaceReady(holder.surface, w, h)
                } else {
                    callbacks?.onSurfaceResized(w, h, liveImeVisible)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceAttached = false
                cleanupGestureAndImeState()
                callbacks?.onSurfaceDestroyed(holder.surface)
            }
        })

        setOnCapturedPointerListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> callbacks?.onPointerMoveExact(ev.x, ev.y)
                MotionEvent.ACTION_BUTTON_PRESS -> {
                    val btn = mapAndroidMouseButtonToX11(ev.actionButton) ?: 1
                    activePeripheralButtons.add(btn)
                    callbacks?.onPointerButton(btn, true)
                }
                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    val btn = mapAndroidMouseButtonToX11(ev.actionButton) ?: 1
                    activePeripheralButtons.remove(btn)
                    callbacks?.onPointerButton(btn, false)
                }
                MotionEvent.ACTION_SCROLL -> {
                    val actions = DesktopGestureEngine.mapPeripheralMotionEvent(
                        ev, desktopW, desktopH, width.coerceAtLeast(1), height.coerceAtLeast(1), viewportState,
                    )
                    dispatchGestureActions(actions)
                }
            }
            true
        }
    }

    fun syncState(
        desktopWidth: Int,
        desktopHeight: Int,
        viewport: DesktopViewportState,
        gestureConfig: DesktopGestureConfig,
        isImeVisible: Boolean,
    ) {
        val modeChanged = gestureConfig.mode != gestureEngine.config.mode ||
            gestureConfig.touchPinchMode != gestureEngine.config.touchPinchMode
        if (modeChanged) {
            cancelTimers()
            dispatchGestureActions(gestureEngine.reset())
        }
        desktopW = desktopWidth.coerceAtLeast(1)
        desktopH = desktopHeight.coerceAtLeast(1)
        viewportState = viewport
        imeVisible = isImeVisible
        gestureEngine.config = gestureConfig
        gestureEngine.updateViewport(desktopW, desktopH, width.coerceAtLeast(1), height.coerceAtLeast(1), viewport)
    }

    fun setHideSystemCursor(hide: Boolean) {
        if (hideSystemCursor == hide) return
        hideSystemCursor = hide
        pointerIcon = if (hide) PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL) else null
        if (hide) releaseHeldInputs()
    }

    fun showSoftKeyboard() {
        requestFocus()
        post {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, 0)
        }
    }

    fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            cancelTimers()
            dispatchGestureActions(gestureEngine.reset())
            releaseHeldInputs()
        }
    }

    override fun onDetachedFromWindow() {
        keepScreenOn = false
        setHideSystemCursor(false)
        cleanupGestureAndImeState()
        super.onDetachedFromWindow()
    }

    private fun releaseHeldInputs() {
        val cb = callbacks
        if (cb != null) {
            if (activeRawKeySyms.isNotEmpty()) {
                val syms = activeRawKeySyms.values.toList(); activeRawKeySyms.clear()
                syms.forEach { cb.onRawKeySym(it, false) }
            }
            if (activePeripheralButtons.isNotEmpty()) {
                val btns = activePeripheralButtons.toList(); activePeripheralButtons.clear()
                btns.forEach { cb.onPointerButton(it, false) }
            }
            if (stylusInRange) { stylusInRange = false; cb.onStylusEvent(0, 0, 0, 0, 0, lastStylusXFp16, lastStylusYFp16) }
        } else {
            activeRawKeySyms.clear(); activePeripheralButtons.clear(); stylusInRange = false
        }
        atomicallyConsumedKeyCodes.clear()
    }

    private fun cleanupGestureAndImeState() {
        cancelTimers()
        dispatchGestureActions(gestureEngine.reset())
        releaseHeldInputs()
        callbacks?.onGestureStrokeStart()
        BaseInputConnection.removeComposingSpans(composingEditable)
        composingEditable.clear()
    }

    private fun cancelTimers() {
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(deferredTapRunnable)
        mainHandler.removeCallbacks(touchCoalesceRunnable)
        longPressScheduled = false; touchCoalesceScheduled = false
        cancelFlingTimer()
    }

    private fun syncTouchCoalesceTimer(nowMs: Long) {
        if (gestureEngine.hasPendingTouchCoalesce) {
            val delayMs = gestureEngine.nextTouchCoalesceDelayMs(nowMs)
            val targetAt = nowMs + delayMs
            if (!touchCoalesceScheduled || targetAt != expectedTouchCoalesceAtMs) {
                mainHandler.removeCallbacks(touchCoalesceRunnable)
                touchCoalesceScheduled = true; expectedTouchCoalesceAtMs = targetAt
                mainHandler.postDelayed(touchCoalesceRunnable, delayMs)
            }
        } else if (touchCoalesceScheduled) {
            mainHandler.removeCallbacks(touchCoalesceRunnable); touchCoalesceScheduled = false
        }
    }

    private fun syncFlingTimer() {
        if (gestureEngine.hasActiveFling) {
            if (!flingScheduled) {
                flingScheduled = true; lastFlingFrameMs = SystemClock.uptimeMillis(); postOnAnimation(flingRunnable)
            }
        } else cancelFlingTimer()
    }

    private fun cancelFlingTimer() {
        if (flingScheduled) { removeCallbacks(flingRunnable); flingScheduled = false }
        lastFlingFrameMs = 0L
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_ACTION_NONE

        return object : BaseInputConnection(this, true) {
            override fun getEditable(): Editable = composingEditable

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                BaseInputConnection.removeComposingSpans(composingEditable)
                composingEditable.clear()
                val str = text?.toString().orEmpty()
                if (str.isNotEmpty()) emitCommittedText(str)
                return true
            }

            override fun finishComposingText(): Boolean {
                val pending = composingEditable.toString()
                val ok = super.finishComposingText()
                if (pending.isNotEmpty()) {
                    composingEditable.clear()
                    emitCommittedText(pending)
                }
                return ok
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (composingEditable.isNotEmpty()) return super.deleteSurroundingText(beforeLength, afterLength)
                val cb = callbacks ?: return true
                val mods = cb.getModifiers()
                if (beforeLength > 0) {
                    val chord = resolveDesktopX11KeySymChord(XK_BACKSPACE, mods)
                    repeat(beforeLength.coerceIn(1, 16)) { cb.onAtomicChord(chord.modifierKeySyms, chord.mainKeySym) }
                    if (mods.hasAny) cb.onConsumeLatchedModifiers()
                }
                if (afterLength > 0) {
                    val chord = resolveDesktopX11KeySymChord(XK_DELETE, mods)
                    repeat(afterLength.coerceIn(1, 16)) { cb.onAtomicChord(chord.modifierKeySyms, chord.mainKeySym) }
                    if (mods.hasAny) cb.onConsumeLatchedModifiers()
                }
                return true
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                emitAtomicKeySymWithMods(XK_RETURN)
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (composingEditable.isNotEmpty()) {
                    if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            composingEditable.delete(composingEditable.length - 1, composingEditable.length)
                        }
                        return true
                    }
                    return super.sendKeyEvent(event)
                }
                val sym = keySymResolver(event)
                if (sym != null && !isX11ModifierKeySym(sym)) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        emitAtomicKeySymWithMods(sym)
                    }
                    return true
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    private fun emitCommittedText(text: String) {
        val cb = callbacks ?: return
        val mods = cb.getModifiers()
        val cps = text.codePoints().toArray()
        if (cps.size == 1 && mods.hasAny) {
            val sym = NativeDisplayBridge.codePointToX11KeySym(cps[0])
            if (sym != null) {
                val chord = resolveDesktopX11KeySymChord(sym, mods)
                cb.onAtomicChord(chord.modifierKeySyms, chord.mainKeySym)
                cb.onConsumeLatchedModifiers()
                return
            }
        }
        cb.onSendText(text)
        if (mods.hasAny) cb.onConsumeLatchedModifiers()
    }

    private fun emitAtomicKeySymWithMods(keySym: Int) {
        val cb = callbacks ?: return
        val mods = cb.getModifiers()
        val chord = resolveDesktopX11KeySymChord(keySym, mods)
        cb.onAtomicChord(chord.modifierKeySyms, chord.mainKeySym)
        if (mods.hasAny) cb.onConsumeLatchedModifiers()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in atomicallyConsumedKeyCodes) {
            // Suppress hardware auto-repeat for keys already dispatched as an atomic chord so
            // repeat events never leak raw KeyPress that onKeyUp would subsequently swallow.
            if (event.repeatCount > 0) return true
            atomicallyConsumedKeyCodes.remove(keyCode)
        }
        val sym = keySymResolver(event) ?: return super.onKeyDown(keyCode, event)
        val cb = callbacks ?: return super.onKeyDown(keyCode, event)
        val mods = cb.getModifiers()
        if (!isX11ModifierKeySym(sym) && mods.hasAny) {
            val chord = resolveDesktopX11KeySymChord(sym, mods)
            cb.onAtomicChord(chord.modifierKeySyms, chord.mainKeySym)
            cb.onConsumeLatchedModifiers()
            atomicallyConsumedKeyCodes.add(keyCode)
            return true
        }
        val resolvedSym = activeRawKeySyms.getOrPut(keyCode) { sym }
        cb.onRawKeySym(resolvedSym, true)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (atomicallyConsumedKeyCodes.remove(keyCode)) return true
        val prevSym = activeRawKeySyms.remove(keyCode)
        val sym = prevSym ?: keySymResolver(event) ?: return super.onKeyUp(keyCode, event)
        callbacks?.onRawKeySym(sym, false)
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT && DesktopGestureEngine.isPeripheralMotionEvent(event)) {
            val actions = dispatchPeripheralMotionEvent(event, width.coerceAtLeast(1), height.coerceAtLeast(1))
            if (actions.isNotEmpty()) {
                dispatchGestureActions(actions)
                return true
            }
        }
        return super.onHoverEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!DesktopGestureEngine.isPeripheralMotionEvent(event)) return super.onGenericMotionEvent(event)
        val vw = width.coerceAtLeast(1)
        val vh = height.coerceAtLeast(1)
        val actions = dispatchPeripheralMotionEvent(event, vw, vh)
        if (actions.isEmpty()) return super.onGenericMotionEvent(event)
        dispatchGestureActions(actions)
        return true
    }

    private fun dispatchPeripheralMotionEvent(event: MotionEvent, vw: Int, vh: Int): List<DesktopGestureAction> {
        val raw = DesktopGestureEngine.mapPeripheralMotionEvent(event, desktopW, desktopH, vw, vh, viewportState)
        raw.forEach { act ->
            when (act) {
                is DesktopGestureAction.ButtonDown -> activePeripheralButtons.add(act.button)
                is DesktopGestureAction.ButtonUp -> activePeripheralButtons.remove(act.button)
                else -> {}
            }
        }
        return raw
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val vw = width.coerceAtLeast(1)
        val vh = height.coerceAtLeast(1)
        gestureEngine.updateViewport(desktopW, desktopH, vw, vh, viewportState)

        if (DesktopGestureEngine.isPeripheralMotionEvent(event)) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                cancelTimers()
                dispatchGestureActions(gestureEngine.reset())
                callbacks?.onGestureStrokeStart()
                if (!hasFocus()) requestFocus()
            } else {
                cancelFlingTimer()
                gestureEngine.cancelFling()
            }
            val actions = dispatchPeripheralMotionEvent(event, vw, vh)
            dispatchGestureActions(actions)
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelFlingTimer()
                gestureEngine.cancelFling()
                mainHandler.removeCallbacks(deferredTapRunnable)
                callbacks?.onGestureStrokeStart()
                if (!hasFocus()) requestFocus()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                cancelFlingTimer()
                gestureEngine.cancelFling()
            }
        }

        val hasLatchedMods = callbacks?.getModifiers()?.hasAny == true
        val actions = gestureEngine.onEvent(GestureEvent.fromMotionEvent(event), hasLatchedModifiers = hasLatchedMods)

        if (gestureEngine.hasPendingLongPress) {
            if (!longPressScheduled) {
                longPressScheduled = true
                expectedLongPressAtMs = event.eventTime + DesktopGestureEngine.LONG_PRESS_MS
                mainHandler.postDelayed(longPressRunnable, DesktopGestureEngine.LONG_PRESS_MS)
            }
        } else if (longPressScheduled) {
            mainHandler.removeCallbacks(longPressRunnable)
            longPressScheduled = false
        }
        syncTouchCoalesceTimer(event.eventTime)

        dispatchGestureActions(actions)
        syncFlingTimer()
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun dispatchGestureActions(actions: List<DesktopGestureAction>) {
        val cb = callbacks ?: return
        val vw = width.coerceAtLeast(1)
        val vh = height.coerceAtLeast(1)
        for (action in actions) {
            when (action) {
                is DesktopGestureAction.MoveAbsolute -> cb.onPointerAbsolute(action.x, action.y)
                is DesktopGestureAction.MoveRelative -> {
                    cb.onPointerMoveExact(action.dx, action.dy)
                    if (viewportState.isZoomed) {
                        val (px, py) = cb.getPointerPos()
                        val (epx, epy) = ViewportTransform.computeEdgePanDelta(
                            px, py, desktopW, desktopH, vw, vh, viewportState,
                        )
                        if (epx != 0f || epy != 0f) {
                            val nextVp = ViewportTransform.applyPanDelta(
                                viewportState, epx, epy, desktopW, desktopH, vw, vh,
                            )
                            viewportState = nextVp
                            cb.onViewportChange(nextVp)
                        }
                    }
                }
                is DesktopGestureAction.ButtonDown -> cb.onPointerButton(action.button, true)
                is DesktopGestureAction.ButtonUp -> cb.onPointerButton(action.button, false)
                is DesktopGestureAction.Click -> {
                    val mods = cb.getModifiers()
                    cb.onAtomicPointerClick(mods.toActiveX11ModifierKeySyms(), action.button)
                    if (mods.hasAny) cb.onConsumeLatchedModifiers()
                }
                is DesktopGestureAction.Scroll -> {
                    val mods = cb.getModifiers()
                    cb.onAtomicScroll(mods.toActiveX11ModifierKeySyms(), action.button)
                    if (mods.hasAny) cb.onConsumeLatchedModifiers()
                }
                is DesktopGestureAction.SmoothScroll -> cb.onSmoothScroll(action.dx1000, action.dy1000)
                is DesktopGestureAction.TouchEvent -> cb.onTouchEvent(action.touchId, action.phase, action.xFp16, action.yFp16)
                DesktopGestureAction.TouchCancelAll -> cb.onTouchCancelAll()
                is DesktopGestureAction.StylusEvent -> {
                    stylusInRange = (action.flags and DesktopStylusFlags.IN_RANGE) != 0
                    lastStylusXFp16 = action.xFp16; lastStylusYFp16 = action.yFp16
                    cb.onStylusEvent(action.flags, action.pressure, action.tiltX, action.tiltY, action.rotation, action.xFp16, action.yFp16)
                }
                is DesktopGestureAction.PinchZoom -> {
                    val nextVp = ViewportTransform.applyPinchZoom(
                        viewportState, action.scaleFactor, action.focusX, action.focusY, desktopW, desktopH, vw, vh,
                    )
                    viewportState = nextVp
                    cb.onViewportChange(nextVp)
                }
                is DesktopGestureAction.ViewportPan -> {
                    val nextVp = ViewportTransform.applyPanDelta(
                        viewportState, action.dx, action.dy, desktopW, desktopH, vw, vh,
                    )
                    viewportState = nextVp
                    cb.onViewportChange(nextVp)
                }
                is DesktopGestureAction.LongPressFeedback -> {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    cb.onLongPressFeedback(action.screenX, action.screenY)
                }
                DesktopGestureAction.FlushDeferredTap -> {
                    mainHandler.removeCallbacks(deferredTapRunnable)
                    expectedDeferredTapAtMs = SystemClock.uptimeMillis() + DesktopGestureEngine.DEFERRED_TAP_WINDOW_MS
                    mainHandler.postDelayed(deferredTapRunnable, DesktopGestureEngine.DEFERRED_TAP_WINDOW_MS)
                }
                DesktopGestureAction.SummonHud -> {
                    cancelFlingTimer()
                    gestureEngine.cancelFling()
                    cb.onTouchCancelAll()
                    cb.onSummonHud()
                }
            }
        }
    }

    companion object {
        private const val XK_BACKSPACE = 0xFF08
        private const val XK_RETURN = 0xFF0D
        private const val XK_DELETE = 0xFFFF

        private fun isX11ModifierKeySym(sym: Int): Boolean =
            sym == 0xFFE1 || sym == 0xFFE2 || sym == 0xFFE3 || sym == 0xFFE4 ||
                sym == 0xFFE9 || sym == 0xFFEA || sym == 0xFFEB || sym == 0xFFEC
    }
}
