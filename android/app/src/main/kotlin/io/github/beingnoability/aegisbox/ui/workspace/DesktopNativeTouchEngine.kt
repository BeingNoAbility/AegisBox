package io.github.beingnoability.aegisbox.ui.workspace

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin 2-finger smooth-scroll velocity estimator and exponential-decay fling generator.
 * Tracks deltas inside a sliding 120ms window, decays velocity by `0.91f` per 16ms tick until
 * speed drops below `25` (`1/1000` units/sec) or [MAX_STEPS], and cancels instantaneously on touch.
 */
class ScrollFlingTracker {
    private data class Sample(val timeMs: Long, val dx1000: Int, val dy1000: Int)

    private val samples = ArrayDeque<Sample>(16)
    private var vx = 0f; private var vy = 0f; private var remX = 0f; private var remY = 0f
    private var stepCount = 0; private var active = false

    val isActive: Boolean get() = active

    fun record(timeMs: Long, dx1000: Int, dy1000: Int) {
        if (dx1000 == 0 && dy1000 == 0) return
        pruneOlderThan(timeMs - VELOCITY_WINDOW_MS)
        samples.addLast(Sample(timeMs, dx1000, dy1000))
    }

    fun startFling(nowMs: Long): Boolean {
        pruneOlderThan(nowMs - VELOCITY_WINDOW_MS)
        if (samples.isEmpty() || nowMs - samples.last().timeMs > MAX_PAUSE_BEFORE_LIFT_MS) { cancel(); return false }
        var sumDx = 0f; var sumDy = 0f
        for (s in samples) { sumDx += s.dx1000; sumDy += s.dy1000 }
        val spanMs = (nowMs - samples.first().timeMs).coerceAtLeast(MIN_VELOCITY_SPAN_MS)
        var rawVx = (sumDx * 1000f) / spanMs; var rawVy = (sumDy * 1000f) / spanMs
        val speed = hypot(rawVx, rawVy)
        samples.clear()
        if (!speed.isFinite() || speed < MIN_LAUNCH_VELOCITY) { cancel(); return false }
        if (speed > MAX_VELOCITY) { val s = MAX_VELOCITY / speed; rawVx *= s; rawVy *= s }
        vx = rawVx; vy = rawVy; remX = 0f; remY = 0f; stepCount = 0; active = true
        return true
    }

    fun step(dtMs: Long = 16L): DesktopGestureAction.SmoothScroll? {
        if (!active) return null
        if (++stepCount > MAX_STEPS) { cancel(); return null }
        val dt = dtMs.coerceIn(1L, 64L)
        val decay = DECAY_PER_16MS.toDouble().pow(dt / 16.0).toFloat()
        vx *= decay; vy *= decay
        if (hypot(vx, vy) < STOP_VELOCITY) { cancel(); return null }
        remX += vx * (dt / 1000f); remY += vy * (dt / 1000f)
        val ex = remX.roundToInt(); val ey = remY.roundToInt(); remX -= ex; remY -= ey
        return if (ex != 0 || ey != 0) DesktopGestureAction.SmoothScroll(ex, ey) else null
    }
    fun cancel() { samples.clear(); vx = 0f; vy = 0f; remX = 0f; remY = 0f; stepCount = 0; active = false }
    fun clearSamples() = samples.clear()
    private fun pruneOlderThan(cutoff: Long) { while (samples.isNotEmpty() && samples.first().timeMs < cutoff) samples.removeFirst() }
    companion object {
        const val VELOCITY_WINDOW_MS = 120L; const val MAX_PAUSE_BEFORE_LIFT_MS = 80L
        const val MIN_VELOCITY_SPAN_MS = 16L; const val DECAY_PER_16MS = 0.91f
        const val STOP_VELOCITY = 25f; const val MIN_LAUNCH_VELOCITY = 150f
        const val MAX_VELOCITY = 40_000f; const val MAX_STEPS = 120
    }
}

/**
 * Pure-Kotlin strict opt-in Native XInput2 Multi-Touch state machine, invoked ONLY when
 * [DesktopInputMode.DIRECT_TOUCH] is paired with [DesktopTouchPinchMode.MULTITOUCH].
 * Implements the 35ms/6dp 1f coalesce buffer, 160ms/8dp/10dp 2f right-click vs dual-finger
 * XI2 passthrough (up to 10 live fingers), 3f stationary tap (ignoring 3f swipe), universal
 * 4f HUD summon (including mid-touch), dark-margin click guard, and latched-modifier `Ctrl+Tap`.
 */
class DesktopNativeTouchEngine(
    density: Float = 1.0f,
    var config: DesktopGestureConfig = DesktopGestureConfig(
        mode = DesktopInputMode.DIRECT_TOUCH,
        touchPinchMode = DesktopTouchPinchMode.MULTITOUCH,
    ),
) {
    private enum class Phase {
        IDLE, ONE_FINGER_COALESCING, ONE_FINGER_OUTSIDE_DESKTOP, ONE_FINGER_MODIFIED_TAP,
        NATIVE_TOUCH_ACTIVE, MULTITOUCH_2F_MAYBE_TAP,
        THREE_FINGER_MAYBE_TAP, THREE_FINGER_IGNORED, FOUR_FINGER_MAYBE_TAP,
    }

    private val safeDensity = density.coerceAtLeast(0.5f)
    private val tapSlopPx = DesktopGestureEngine.TAP_SLOP_DP * safeDensity
    private val coalesceSlopPx = ONE_FINGER_COALESCE_SLOP_DP * safeDensity
    private val mt2fMidSlopPx = MULTITOUCH_2F_MID_SLOP_DP * safeDensity
    private val mt2fSpanSlopPx = MULTITOUCH_2F_SPAN_SLOP_DP * safeDensity
    private val multiTapSlopPx = DesktopGestureEngine.MULTI_TAP_SLOP_DP * safeDensity

    private var desktopW = 1280; private var desktopH = 720; private var viewW = 1280; private var viewH = 720
    private var viewport = DesktopViewportState()
    private var phase = Phase.IDLE; private var primaryId = -1; private var maxPointers = 0
    private var downX = 0f; private var downY = 0f; private var downTimeMs = 0L; private var maxDistFromDown = 0f
    private var bufferedPointer: GesturePointer? = null; private var coalesceDeadlineMs = 0L

    private val activeTouchIds = LinkedHashSet<Int>(MAX_TOUCH_POINTS)
    private val lastTouchFp16 = HashMap<Int, Pair<Int, Int>>(MAX_TOUCH_POINTS)
    private val mt2fStart = LinkedHashMap<Int, Pair<Float, Float>>(2)
    private val mt2fLatest = HashMap<Int, Pair<Float, Float>>(2)
    private val mt2fAlive = LinkedHashSet<Int>(2)

    private var multiStartTimeMs = 0L; private var multiStartMidX = 0f; private var multiStartMidY = 0f
    private var multiMaxMidDist = 0f; private var initialSpan = 0f; private var maxSpanDelta = 0f
    private val fourStartPos = HashMap<Int, Pair<Float, Float>>(4)
    private var nativeFourWatch = false; private var nativeFourStartMs = 0L

    val hasPendingTouchCoalesce: Boolean get() = phase == Phase.ONE_FINGER_COALESCING || phase == Phase.MULTITOUCH_2F_MAYBE_TAP
    val activeTouchCount: Int get() = activeTouchIds.size
    fun nextTouchCoalesceDelayMs(nowMs: Long): Long = if (hasPendingTouchCoalesce) (coalesceDeadlineMs - nowMs).coerceAtLeast(0L) else 0L
    fun updateViewport(desktopWidth: Int, desktopHeight: Int, viewWidth: Int, viewHeight: Int, viewportState: DesktopViewportState = viewport) {
        desktopW = desktopWidth.coerceAtLeast(1); desktopH = desktopHeight.coerceAtLeast(1)
        viewW = viewWidth.coerceAtLeast(1); viewH = viewHeight.coerceAtLeast(1); viewport = viewportState
    }

    fun reset(): List<DesktopGestureAction> {
        val out = if (activeTouchIds.isNotEmpty()) listOf(DesktopGestureAction.TouchCancelAll) else emptyList()
        clearAllState(); return out
    }

    fun onCoalesceTimeout(nowMs: Long): List<DesktopGestureAction> {
        if (!hasPendingTouchCoalesce || nowMs < coalesceDeadlineMs) return emptyList()
        val out = mutableListOf<DesktopGestureAction>()
        if (phase == Phase.ONE_FINGER_COALESCING) {
            val p = bufferedPointer ?: return emptyList(); bufferedPointer = null
            emitTouchBegin(p.id, p.x, p.y, out); phase = Phase.NATIVE_TOUCH_ACTIVE
        } else if (phase == Phase.MULTITOUCH_2F_MAYBE_TAP) flushMultitouch2fBuffer(null, out)
        return out
    }

    fun onEvent(event: GestureEvent, hasLatchedModifiers: Boolean = false): List<DesktopGestureAction> {
        val out = mutableListOf<DesktopGestureAction>()
        when (event.type) {
            GestureEventType.DOWN -> handleDown(event, hasLatchedModifiers, out)
            GestureEventType.POINTER_DOWN -> handlePointerDown(event, hasLatchedModifiers, out)
            GestureEventType.MOVE -> handleMove(event, out)
            GestureEventType.POINTER_UP -> handlePointerUp(event, out)
            GestureEventType.UP -> handleUp(event, out)
            GestureEventType.CANCEL -> out.addAll(reset())
        }
        return out
    }

    private fun handleDown(event: GestureEvent, hasLatchedModifiers: Boolean, out: MutableList<DesktopGestureAction>) {
        if (activeTouchIds.isNotEmpty()) out.add(DesktopGestureAction.TouchCancelAll)
        clearAllState()
        val p = event.pointers.firstOrNull() ?: return
        primaryId = p.id; downX = p.x; downY = p.y; downTimeMs = event.eventTimeMs; maxPointers = 1
        if (!isInsideDesktop(p.x, p.y)) { phase = Phase.ONE_FINGER_OUTSIDE_DESKTOP; return }
        if (hasLatchedModifiers) { phase = Phase.ONE_FINGER_MODIFIED_TAP; return }
        bufferedPointer = p; coalesceDeadlineMs = event.eventTimeMs + ONE_FINGER_COALESCE_MS; phase = Phase.ONE_FINGER_COALESCING
    }

    private fun handlePointerDown(event: GestureEvent, hasLatchedModifiers: Boolean, out: MutableList<DesktopGestureAction>) {
        val count = event.pointers.size
        if (count > maxPointers) maxPointers = count
        if (phase == Phase.NATIVE_TOUCH_ACTIVE) {
            addActiveTouchesForNewPointers(event, out)
            if (count == 4 && maxPointers == 4) {
                fourStartPos.clear(); for (p in event.pointers) fourStartPos[p.id] = p.x to p.y
                nativeFourStartMs = event.eventTimeMs; nativeFourWatch = true
            } else if (count >= 5) { nativeFourWatch = false; fourStartPos.clear() }
            return
        }
        if (count >= 5) { cancelActiveTouchesIfAny(out); clearBuffers(); fourStartPos.clear(); phase = Phase.IDLE; return }
        if (count == 4) {
            val eligible = when (phase) {
                Phase.THREE_FINGER_MAYBE_TAP ->
                    (event.eventTimeMs - multiStartTimeMs) < DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS && multiMaxMidDist < multiTapSlopPx
                Phase.MULTITOUCH_2F_MAYBE_TAP, Phase.ONE_FINGER_COALESCING,
                Phase.ONE_FINGER_OUTSIDE_DESKTOP, Phase.ONE_FINGER_MODIFIED_TAP -> true
                else -> false
            }
            cancelActiveTouchesIfAny(out); clearBuffers(); fourStartPos.clear()
            if (maxPointers == 4 && eligible) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs; multiStartMidX = cx; multiStartMidY = cy; multiMaxMidDist = 0f
                for (p in event.pointers) fourStartPos[p.id] = p.x to p.y
                phase = Phase.FOUR_FINGER_MAYBE_TAP
            } else phase = Phase.IDLE
            return
        }
        if (count == 3) {
            cancelActiveTouchesIfAny(out); clearBuffers()
            if (maxPointers == 3) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs; multiStartMidX = cx; multiStartMidY = cy
                multiMaxMidDist = 0f; phase = Phase.THREE_FINGER_MAYBE_TAP
            } else phase = Phase.IDLE
            return
        }
        if (count == 2 && maxPointers == 2) {
            val p0 = event.pointers[0]; val p1 = event.pointers[1]
            if (!hasLatchedModifiers && phase == Phase.ONE_FINGER_COALESCING) initMultitouch2fMaybeTap(event, p0, p1)
            else if (phase != Phase.ONE_FINGER_OUTSIDE_DESKTOP && phase != Phase.ONE_FINGER_MODIFIED_TAP) { clearBuffers(); phase = Phase.IDLE }
        }
    }

    private fun handleMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        when (phase) {
            Phase.ONE_FINGER_COALESCING -> {
                val p = event.pointers.firstOrNull { it.id == primaryId } ?: event.pointers.firstOrNull() ?: return
                maxDistFromDown = maxOf(maxDistFromDown, hypot(p.x - downX, p.y - downY))
                if (maxDistFromDown >= coalesceSlopPx || event.eventTimeMs >= coalesceDeadlineMs) {
                    val s = bufferedPointer ?: p; bufferedPointer = null
                    emitTouchBegin(s.id, s.x, s.y, out); emitTouchUpdateIfMoved(p.id, p.x, p.y, out)
                    phase = Phase.NATIVE_TOUCH_ACTIVE
                }
            }
            Phase.ONE_FINGER_MODIFIED_TAP -> event.pointers.firstOrNull { it.id == primaryId }?.let {
                maxDistFromDown = maxOf(maxDistFromDown, hypot(it.x - downX, it.y - downY))
            }
            Phase.NATIVE_TOUCH_ACTIVE -> {
                if (nativeFourWatch && (
                        (event.eventTimeMs - nativeFourStartMs) >= DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS ||
                            anyMovedPast(event.pointers, fourStartPos, multiTapSlopPx)
                        )
                ) { nativeFourWatch = false; fourStartPos.clear() }
                for (p in event.pointers) if (p.id in activeTouchIds) emitTouchUpdateIfMoved(p.id, p.x, p.y, out)
            }
            Phase.MULTITOUCH_2F_MAYBE_TAP -> handleMultitouch2fMove(event, out)
            Phase.THREE_FINGER_MAYBE_TAP -> if (event.pointers.size >= 3) {
                val (cx, cy) = centroid(event.pointers)
                multiMaxMidDist = maxOf(multiMaxMidDist, hypot(cx - multiStartMidX, cy - multiStartMidY))
                if (multiMaxMidDist >= multiTapSlopPx) phase = Phase.THREE_FINGER_IGNORED
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> if (
                (event.eventTimeMs - multiStartTimeMs) >= DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS ||
                anyMovedPast(event.pointers, fourStartPos, multiTapSlopPx)
            ) { fourStartPos.clear(); phase = Phase.IDLE }
            else -> Unit
        }
    }

    private fun handleMultitouch2fMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        for (p in event.pointers) if (p.id in mt2fAlive) mt2fLatest[p.id] = p.x to p.y
        val elapsed = event.eventTimeMs - multiStartTimeMs
        if (event.pointers.size >= 2) {
            val p0 = event.pointers[0]; val p1 = event.pointers[1]
            val midX = (p0.x + p1.x) * 0.5f; val midY = (p0.y + p1.y) * 0.5f
            val span = hypot(p1.x - p0.x, p1.y - p0.y)
            multiMaxMidDist = maxOf(multiMaxMidDist, hypot(midX - multiStartMidX, midY - multiStartMidY))
            maxSpanDelta = maxOf(maxSpanDelta, abs(span - initialSpan))
            if (multiMaxMidDist >= mt2fMidSlopPx || maxSpanDelta >= mt2fSpanSlopPx || elapsed >= MULTITOUCH_2F_TAP_MS) {
                flushMultitouch2fBuffer(event.pointers, out)
            }
        } else {
            val rem = event.pointers.firstOrNull { it.id in mt2fAlive } ?: return
            val s = mt2fStart[rem.id] ?: return
            if (hypot(rem.x - s.first, rem.y - s.second) >= mt2fMidSlopPx || elapsed >= MULTITOUCH_2F_TAP_MS) {
                flushMultitouch2fBuffer(event.pointers, out)
            }
        }
    }

    private fun handlePointerUp(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val lifted = event.pointers.getOrNull(event.actionIndex)
        when (phase) {
            Phase.NATIVE_TOUCH_ACTIVE -> if (lifted != null && activeTouchIds.remove(lifted.id)) {
                val s = fourStartPos[lifted.id]
                if (nativeFourWatch && s != null && hypot(lifted.x - s.first, lifted.y - s.second) >= multiTapSlopPx) {
                    nativeFourWatch = false; fourStartPos.clear()
                }
                val (xf, yf) = fp16(lifted.x, lifted.y); lastTouchFp16.remove(lifted.id)
                out.add(DesktopGestureAction.TouchEvent(lifted.id, DesktopTouchPhase.END, xf, yf))
            }
            Phase.MULTITOUCH_2F_MAYBE_TAP -> if (lifted != null) mt2fAlive.remove(lifted.id)
            else -> Unit
        }
    }

    private fun handleUp(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val multiElapsed = event.eventTimeMs - multiStartTimeMs
        when (phase) {
            Phase.ONE_FINGER_COALESCING -> {
                val s = bufferedPointer
                val p = event.pointers.firstOrNull { it.id == primaryId } ?: event.pointers.firstOrNull() ?: s
                if (s != null && p != null) {
                    val (sxf, syf) = fp16(s.x, s.y); val (exf, eyf) = fp16(p.x, p.y)
                    out.add(DesktopGestureAction.TouchEvent(s.id, DesktopTouchPhase.BEGIN, sxf, syf))
                    out.add(DesktopGestureAction.TouchEvent(s.id, DesktopTouchPhase.END, exf, eyf))
                }
            }
            Phase.ONE_FINGER_MODIFIED_TAP -> if (
                maxPointers == 1 && (event.eventTimeMs - downTimeMs) < MODIFIED_TAP_MAX_DURATION_MS && maxDistFromDown < tapSlopPx
            ) emitDirectClickAt(downX, downY, 1, out)
            Phase.NATIVE_TOUCH_ACTIVE -> {
                val fourValid = nativeFourWatch &&
                    (event.eventTimeMs - nativeFourStartMs) < DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS &&
                    !anyMovedPast(event.pointers, fourStartPos, multiTapSlopPx)
                if (fourValid) { out.add(DesktopGestureAction.TouchCancelAll); out.add(DesktopGestureAction.SummonHud) }
                else {
                    for (p in event.pointers) if (activeTouchIds.remove(p.id)) {
                        val (xf, yf) = fp16(p.x, p.y); lastTouchFp16.remove(p.id)
                        out.add(DesktopGestureAction.TouchEvent(p.id, DesktopTouchPhase.END, xf, yf))
                    }
                    for (id in activeTouchIds.toList()) {
                        val (xf, yf) = lastTouchFp16.remove(id) ?: (0 to 0)
                        out.add(DesktopGestureAction.TouchEvent(id, DesktopTouchPhase.END, xf, yf))
                    }
                }
            }
            Phase.MULTITOUCH_2F_MAYBE_TAP -> if (
                maxPointers == 2 && multiElapsed < MULTITOUCH_2F_TAP_MS &&
                multiMaxMidDist < mt2fMidSlopPx && maxSpanDelta < mt2fSpanSlopPx && isInsideDesktop(multiStartMidX, multiStartMidY)
            ) emitDirectClickAt(multiStartMidX, multiStartMidY, 3, out)
            Phase.THREE_FINGER_MAYBE_TAP -> if (
                maxPointers == 3 && multiElapsed < DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS && multiMaxMidDist < multiTapSlopPx
            ) when (config.threeFingerTapAction) {
                ThreeFingerTapAction.MIDDLE_CLICK -> if (isInsideDesktop(multiStartMidX, multiStartMidY)) emitDirectClickAt(multiStartMidX, multiStartMidY, 2, out)
                ThreeFingerTapAction.OPEN_HUD -> out.add(DesktopGestureAction.SummonHud)
                ThreeFingerTapAction.DISABLED -> Unit
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> if (
                maxPointers == 4 && multiElapsed < DesktopGestureEngine.MULTI_TAP_MAX_DURATION_MS &&
                !anyMovedPast(event.pointers, fourStartPos, multiTapSlopPx)
            ) out.add(DesktopGestureAction.SummonHud)
            else -> Unit
        }
        clearAllState()
    }

    private fun initMultitouch2fMaybeTap(event: GestureEvent, p0: GesturePointer, p1: GesturePointer) {
        val buf = bufferedPointer; bufferedPointer = null; mt2fStart.clear(); mt2fLatest.clear(); mt2fAlive.clear()
        mt2fStart[p0.id] = if (buf != null && buf.id == p0.id) (buf.x to buf.y) else (p0.x to p0.y)
        mt2fStart[p1.id] = if (buf != null && buf.id == p1.id) (buf.x to buf.y) else (p1.x to p1.y)
        mt2fLatest[p0.id] = p0.x to p0.y; mt2fLatest[p1.id] = p1.x to p1.y; mt2fAlive.add(p0.id); mt2fAlive.add(p1.id)
        multiStartTimeMs = event.eventTimeMs; coalesceDeadlineMs = event.eventTimeMs + MULTITOUCH_2F_TAP_MS
        multiStartMidX = (p0.x + p1.x) * 0.5f; multiStartMidY = (p0.y + p1.y) * 0.5f
        initialSpan = hypot(p1.x - p0.x, p1.y - p0.y); multiMaxMidDist = 0f; maxSpanDelta = 0f
        phase = Phase.MULTITOUCH_2F_MAYBE_TAP
    }

    private fun flushMultitouch2fBuffer(livePointers: List<GesturePointer>?, out: MutableList<DesktopGestureAction>) {
        val liveById = livePointers?.associateBy { it.id }; val toFlush = mt2fAlive.toList()
        for (id in toFlush) (mt2fStart[id] ?: liveById?.get(id)?.let { it.x to it.y })?.let { emitTouchBegin(id, it.first, it.second, out) }
        for (id in toFlush) (liveById?.get(id)?.let { it.x to it.y } ?: mt2fLatest[id])?.let { emitTouchUpdateIfMoved(id, it.first, it.second, out) }
        mt2fStart.clear(); mt2fLatest.clear(); mt2fAlive.clear(); phase = Phase.NATIVE_TOUCH_ACTIVE
    }

    private fun addActiveTouchesForNewPointers(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        event.pointers.getOrNull(event.actionIndex)?.let { ap ->
            if (ap.id !in activeTouchIds && activeTouchIds.size < MAX_TOUCH_POINTS) emitTouchBegin(ap.id, ap.x, ap.y, out)
        }
        for (p in event.pointers) if (p.id !in activeTouchIds && activeTouchIds.size < MAX_TOUCH_POINTS) emitTouchBegin(p.id, p.x, p.y, out)
    }

    private fun emitTouchBegin(id: Int, sx: Float, sy: Float, out: MutableList<DesktopGestureAction>) {
        val fp = fp16(sx, sy); activeTouchIds.add(id); lastTouchFp16[id] = fp
        out.add(DesktopGestureAction.TouchEvent(id, DesktopTouchPhase.BEGIN, fp.first, fp.second))
    }
    private fun emitTouchUpdateIfMoved(id: Int, sx: Float, sy: Float, out: MutableList<DesktopGestureAction>) {
        val fp = fp16(sx, sy); if (lastTouchFp16[id] == fp) return
        lastTouchFp16[id] = fp; out.add(DesktopGestureAction.TouchEvent(id, DesktopTouchPhase.UPDATE, fp.first, fp.second))
    }
    private fun emitDirectClickAt(sx: Float, sy: Float, button: Int, out: MutableList<DesktopGestureAction>) {
        val (dx, dy) = ViewportTransform.screenToDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport)
        out.add(DesktopGestureAction.MoveAbsolute(dx, dy)); out.add(DesktopGestureAction.Click(button))
    }
    private fun cancelActiveTouchesIfAny(out: MutableList<DesktopGestureAction>) {
        if (activeTouchIds.isNotEmpty()) { out.add(DesktopGestureAction.TouchCancelAll); activeTouchIds.clear(); lastTouchFp16.clear() }
    }
    private fun clearBuffers() { bufferedPointer = null; mt2fStart.clear(); mt2fLatest.clear(); mt2fAlive.clear() }
    private fun clearAllState() {
        phase = Phase.IDLE; primaryId = -1; maxPointers = 0; maxDistFromDown = 0f; coalesceDeadlineMs = 0L
        activeTouchIds.clear(); lastTouchFp16.clear(); clearBuffers(); nativeFourWatch = false; fourStartPos.clear()
    }
    private fun anyMovedPast(pointers: List<GesturePointer>, starts: Map<Int, Pair<Float, Float>>, slopPx: Float): Boolean =
        pointers.any { pt -> starts[pt.id]?.let { hypot(pt.x - it.first, pt.y - it.second) >= slopPx } == true }
    private fun isInsideDesktop(sx: Float, sy: Float): Boolean =
        ViewportTransform.isInsideDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport, tapSlopPx)
    private fun fp16(sx: Float, sy: Float): Pair<Int, Int> = screenToDesktopFp16(sx, sy, desktopW, desktopH, viewW, viewH, viewport)
    private fun centroid(pointers: List<GesturePointer>): Pair<Float, Float> {
        if (pointers.isEmpty()) return 0f to 0f
        var sx = 0f; var sy = 0f; for (p in pointers) { sx += p.x; sy += p.y }
        val inv = 1f / pointers.size; return (sx * inv) to (sy * inv)
    }
    companion object {
        const val ONE_FINGER_COALESCE_MS = 35L; const val ONE_FINGER_COALESCE_SLOP_DP = 6f
        const val MULTITOUCH_2F_TAP_MS = 160L; const val MULTITOUCH_2F_MID_SLOP_DP = 8f
        const val MULTITOUCH_2F_SPAN_SLOP_DP = 10f; const val MODIFIED_TAP_MAX_DURATION_MS = 600L
        const val SCROLL_PIXELS_PER_UNIT_DP = 42f; const val MAX_TOUCH_POINTS = 10
    }
}
