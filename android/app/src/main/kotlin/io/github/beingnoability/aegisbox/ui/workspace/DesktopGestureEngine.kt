package io.github.beingnoability.aegisbox.ui.workspace

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure-Kotlin dual-mode remote-desktop touch gesture state machine (100% JVM unit-testable).
 *
 * Implements Trackpad (viewport-scale-aware EMA-smoothed relative movement with jump-free slop
 * exit, 130ms double-tap-drag, 450ms long-press right-click), default Direct Touch Desktop
 * core-pointer mode (double/triple-tap snap, 450ms long-press right-click, reliable drag-and-drop,
 * 2f tap right-click, 2f smooth scroll + fling, pinch zoom, zoomed pan, 3f tap, universal 4f HUD
 * summon), and delegates opt-in [DesktopTouchPinchMode.MULTITOUCH] in [DesktopInputMode.DIRECT_TOUCH]
 * to [DesktopNativeTouchEngine].
 */
class DesktopGestureEngine(
    density: Float = 1.0f,
    config: DesktopGestureConfig = DesktopGestureConfig(),
) {
    private enum class Phase {
        IDLE, ONE_FINGER_MAYBE_TAP, TRACKPAD_MOVE, TRACKPAD_TAP2_PENDING,
        TRACKPAD_DRAGGING, DIRECT_MAYBE_TAP, DIRECT_DRAGGING, DIRECT_OUTSIDE_DESKTOP,
        LONG_PRESS_FIRED,
        MULTI_UNDECIDED, MULTI_SCROLL, MULTI_PAN, MULTI_PINCH,
        THREE_FINGER_MAYBE_TAP, THREE_FINGER_IGNORED, FOUR_FINGER_MAYBE_TAP,
    }

    private data class DeferredTap(val upTimeMs: Long, val x: Float, val y: Float)
    private data class DirectTap(
        val upTimeMs: Long,
        val screenX: Float,
        val screenY: Float,
        val desktopX: Int,
        val desktopY: Int,
    )

    private val nativeTouchEngine = DesktopNativeTouchEngine(density, config)
    private val scrollFling = ScrollFlingTracker()

    var config: DesktopGestureConfig = config
        set(value) {
            if (value.mode != field.mode || value.touchPinchMode != field.touchPinchMode) {
                lastDirectTap = null; deferredTap = null
            }
            field = value
            nativeTouchEngine.config = value
        }

    private val safeDensity = density.coerceAtLeast(0.5f)
    private val tapSlopPx = TAP_SLOP_DP * safeDensity
    private val trackpadSlopPx = TRACKPAD_SLOP_DP * safeDensity
    private val doubleTapSlopPx = DOUBLE_TAP_SLOP_DP * safeDensity
    private val multiTapSlopPx = MULTI_TAP_SLOP_DP * safeDensity
    private val pinchDisambigPx = PINCH_DISAMBIG_DP * safeDensity
    private val scrollStepPx = SCROLL_STEP_DP * safeDensity

    private var desktopW = 1280; private var desktopH = 720
    private var viewW = 1280; private var viewH = 720
    private var viewport = DesktopViewportState()

    private var phase = Phase.IDLE; private var primaryId = -1
    private var downX = 0f; private var downY = 0f; private var downTimeMs = 0L
    private var lastX = 0f; private var lastY = 0f; private var lastMoveTimeMs = 0L
    private var maxDistFromDown = 0f; private var emaSpeedDpS = 0f
    private var deferredTap: DeferredTap? = null
    private var lastDirectTap: DirectTap? = null

    private var maxPointers = 0; private var multiStartTimeMs = 0L
    private var multiStartMidX = 0f; private var multiStartMidY = 0f
    private var lastMidX = 0f; private var lastMidY = 0f
    private var multiMaxMidDist = 0f; private var initialSpan = 0f; private var lastSpan = 0f
    private var scrollAccumX = 0f; private var scrollAccumY = 0f
    private var smoothRemX = 0f; private var smoothRemY = 0f
    private var flingLaunchedForStroke = false
    private val fourFingerStartPos = HashMap<Int, Pair<Float, Float>>(4)

    private val isNativeMultitouchActive: Boolean
        get() = config.mode == DesktopInputMode.DIRECT_TOUCH && config.touchPinchMode == DesktopTouchPinchMode.MULTITOUCH

    val hasPendingLongPress: Boolean
        get() = (config.mode == DesktopInputMode.TRACKPAD && phase == Phase.ONE_FINGER_MAYBE_TAP) ||
            (config.mode == DesktopInputMode.DIRECT_TOUCH && !isNativeMultitouchActive && phase == Phase.DIRECT_MAYBE_TAP)
    val hasPendingDeferredTap: Boolean
        get() = config.mode == DesktopInputMode.TRACKPAD && deferredTap != null
    val hasPendingTouchCoalesce: Boolean
        get() = isNativeMultitouchActive && nativeTouchEngine.hasPendingTouchCoalesce
    val hasActiveFling: Boolean
        get() = !isNativeMultitouchActive && scrollFling.isActive

    fun nextTouchCoalesceDelayMs(nowMs: Long): Long =
        if (isNativeMultitouchActive) nativeTouchEngine.nextTouchCoalesceDelayMs(nowMs) else 0L

    fun onTouchCoalesceTimeout(nowMs: Long): List<DesktopGestureAction> =
        if (isNativeMultitouchActive) nativeTouchEngine.onCoalesceTimeout(nowMs) else emptyList()

    fun onFlingTick(dtMs: Long = 16L): List<DesktopGestureAction> =
        if (isNativeMultitouchActive) emptyList() else listOfNotNull(scrollFling.step(dtMs))

    fun cancelFling() = scrollFling.cancel()

    fun updateViewport(
        desktopWidth: Int, desktopHeight: Int, viewWidth: Int, viewHeight: Int,
        viewportState: DesktopViewportState = viewport,
    ) {
        val dw = desktopWidth.coerceAtLeast(1); val dh = desktopHeight.coerceAtLeast(1)
        val vw = viewWidth.coerceAtLeast(1); val vh = viewHeight.coerceAtLeast(1)
        if (dw != desktopW || dh != desktopH || vw != viewW || vh != viewH || viewportState != viewport) {
            lastDirectTap = null
        }
        desktopW = dw; desktopH = dh; viewW = vw; viewH = vh; viewport = viewportState
        nativeTouchEngine.updateViewport(dw, dh, vw, vh, viewportState)
    }

    fun reset(): List<DesktopGestureAction> {
        scrollFling.cancel()
        val out = mutableListOf<DesktopGestureAction>()
        if (phase == Phase.TRACKPAD_DRAGGING || phase == Phase.DIRECT_DRAGGING) {
            out.add(DesktopGestureAction.ButtonUp(1))
        }
        out.addAll(nativeTouchEngine.reset())
        phase = Phase.IDLE; primaryId = -1; maxPointers = 0
        deferredTap = null; lastDirectTap = null; emaSpeedDpS = 0f
        scrollAccumX = 0f; scrollAccumY = 0f; smoothRemX = 0f; smoothRemY = 0f
        flingLaunchedForStroke = false; fourFingerStartPos.clear()
        return out
    }

    fun onDeferredTapTimeout(nowMs: Long): List<DesktopGestureAction> {
        if (config.mode != DesktopInputMode.TRACKPAD) return emptyList()
        val pending = deferredTap ?: return emptyList()
        if (nowMs - pending.upTimeMs < DEFERRED_TAP_WINDOW_MS || phase == Phase.TRACKPAD_TAP2_PENDING) return emptyList()
        deferredTap = null
        return listOf(DesktopGestureAction.Click(1))
    }

    fun onLongPressTimeout(nowMs: Long): List<DesktopGestureAction> {
        if (config.mode == DesktopInputMode.TRACKPAD && phase == Phase.ONE_FINGER_MAYBE_TAP) {
            if (nowMs - downTimeMs < LONG_PRESS_MS || maxDistFromDown >= trackpadSlopPx) return emptyList()
            phase = Phase.LONG_PRESS_FIRED
            return listOf(DesktopGestureAction.LongPressFeedback(downX, downY), DesktopGestureAction.Click(3))
        }
        if (config.mode == DesktopInputMode.DIRECT_TOUCH && !isNativeMultitouchActive && phase == Phase.DIRECT_MAYBE_TAP) {
            if (nowMs - downTimeMs < LONG_PRESS_MS || maxDistFromDown >= tapSlopPx) return emptyList()
            phase = Phase.LONG_PRESS_FIRED; lastDirectTap = null
            val (dx, dy) = toDesktop(downX, downY)
            return listOf(
                DesktopGestureAction.LongPressFeedback(downX, downY),
                DesktopGestureAction.MoveAbsolute(dx, dy),
                DesktopGestureAction.Click(3),
            )
        }
        return emptyList()
    }

    fun onEvent(event: GestureEvent, hasLatchedModifiers: Boolean = false): List<DesktopGestureAction> {
        if (isNativeMultitouchActive) {
            scrollFling.cancel()
            return nativeTouchEngine.onEvent(event, hasLatchedModifiers)
        }
        val out = mutableListOf<DesktopGestureAction>()
        when (event.type) {
            GestureEventType.DOWN -> handleDown(event, out)
            GestureEventType.POINTER_DOWN -> handlePointerDown(event, out)
            GestureEventType.MOVE -> handleMove(event, hasLatchedModifiers, out)
            GestureEventType.POINTER_UP -> handlePointerUp(event, hasLatchedModifiers)
            GestureEventType.UP -> handleUp(event, hasLatchedModifiers, out)
            GestureEventType.CANCEL -> out.addAll(reset())
        }
        return out
    }

    private fun handleDown(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        scrollFling.cancel()
        val p = event.pointers.firstOrNull() ?: return
        primaryId = p.id; downX = p.x; downY = p.y; lastX = p.x; lastY = p.y
        downTimeMs = event.eventTimeMs; lastMoveTimeMs = event.eventTimeMs
        maxDistFromDown = 0f; maxPointers = 1; emaSpeedDpS = 0f
        scrollAccumX = 0f; scrollAccumY = 0f; smoothRemX = 0f; smoothRemY = 0f
        flingLaunchedForStroke = false; fourFingerStartPos.clear()

        if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
            if (!isInsideDesktop(p.x, p.y)) { phase = Phase.DIRECT_OUTSIDE_DESKTOP; lastDirectTap = null; return }
            phase = Phase.DIRECT_MAYBE_TAP
            return
        }
        val pending = deferredTap
        if (pending != null) {
            val withinTime = (event.eventTimeMs - pending.upTimeMs) <= DEFERRED_TAP_WINDOW_MS
            val withinDist = hypot(p.x - pending.x, p.y - pending.y) <= doubleTapSlopPx
            if (withinTime && withinDist) { phase = Phase.TRACKPAD_TAP2_PENDING; return }
            deferredTap = null; out.add(DesktopGestureAction.Click(1))
        }
        phase = Phase.ONE_FINGER_MAYBE_TAP
    }

    private fun handlePointerDown(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        scrollFling.cancel()
        val count = event.pointers.size
        if (phase == Phase.TRACKPAD_DRAGGING || phase == Phase.DIRECT_DRAGGING) out.add(DesktopGestureAction.ButtonUp(1))
        if (phase == Phase.TRACKPAD_TAP2_PENDING) deferredTap = null
        lastDirectTap = null
        if (count > maxPointers) maxPointers = count
        if (count >= 5) {
            fourFingerStartPos.clear(); phase = Phase.IDLE
        } else if (count == 4) {
            val eligiblePrior = when (phase) {
                Phase.THREE_FINGER_MAYBE_TAP ->
                    (event.eventTimeMs - multiStartTimeMs) < MULTI_TAP_MAX_DURATION_MS && multiMaxMidDist < multiTapSlopPx
                Phase.MULTI_UNDECIDED, Phase.ONE_FINGER_MAYBE_TAP, Phase.TRACKPAD_TAP2_PENDING,
                Phase.DIRECT_MAYBE_TAP, Phase.DIRECT_OUTSIDE_DESKTOP -> true
                else -> false
            }
            if (maxPointers == 4 && eligiblePrior) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs; multiStartMidX = cx; multiStartMidY = cy
                lastMidX = cx; lastMidY = cy; multiMaxMidDist = 0f; fourFingerStartPos.clear()
                for (p in event.pointers) fourFingerStartPos[p.id] = p.x to p.y
                phase = Phase.FOUR_FINGER_MAYBE_TAP
            } else { fourFingerStartPos.clear(); phase = Phase.IDLE }
        } else if (count == 3) {
            if (maxPointers == 3) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs; multiStartMidX = cx; multiStartMidY = cy
                lastMidX = cx; lastMidY = cy; multiMaxMidDist = 0f; phase = Phase.THREE_FINGER_MAYBE_TAP
            } else { fourFingerStartPos.clear(); phase = Phase.IDLE }
        } else if (count == 2 && maxPointers == 2) {
            val p0 = event.pointers[0]; val p1 = event.pointers[1]
            val midX = (p0.x + p1.x) * 0.5f; val midY = (p0.y + p1.y) * 0.5f
            val span = hypot(p1.x - p0.x, p1.y - p0.y)
            multiStartTimeMs = event.eventTimeMs; multiStartMidX = midX; multiStartMidY = midY
            lastMidX = midX; lastMidY = midY; multiMaxMidDist = 0f; initialSpan = span; lastSpan = span
            scrollAccumX = 0f; scrollAccumY = 0f; smoothRemX = 0f; smoothRemY = 0f
            flingLaunchedForStroke = false; scrollFling.clearSamples(); phase = Phase.MULTI_UNDECIDED
        }
    }

    private fun handleMove(event: GestureEvent, hasLatchedModifiers: Boolean, out: MutableList<DesktopGestureAction>) {
        when (phase) {
            Phase.ONE_FINGER_MAYBE_TAP, Phase.TRACKPAD_MOVE, Phase.TRACKPAD_TAP2_PENDING,
            Phase.TRACKPAD_DRAGGING, Phase.DIRECT_MAYBE_TAP, Phase.DIRECT_DRAGGING -> handleSingleFingerMove(event, out)
            Phase.MULTI_UNDECIDED, Phase.MULTI_SCROLL, Phase.MULTI_PAN, Phase.MULTI_PINCH ->
                handleTwoFingerMove(event, hasLatchedModifiers, out)
            Phase.THREE_FINGER_MAYBE_TAP -> if (event.pointers.size >= 3) {
                val (cx, cy) = centroid(event.pointers)
                multiMaxMidDist = maxOf(multiMaxMidDist, hypot(cx - multiStartMidX, cy - multiStartMidY))
                if (multiMaxMidDist >= multiTapSlopPx) phase = Phase.THREE_FINGER_IGNORED
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> {
                val timedOut = (event.eventTimeMs - multiStartTimeMs) >= MULTI_TAP_MAX_DURATION_MS
                val movedPastSlop = event.pointers.any { p ->
                    val s = fourFingerStartPos[p.id] ?: return@any false
                    hypot(p.x - s.first, p.y - s.second) >= multiTapSlopPx
                }
                if (timedOut || movedPastSlop) { fourFingerStartPos.clear(); phase = Phase.IDLE }
            }
            else -> Unit
        }
    }

    private fun handleSingleFingerMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val primary = event.pointers.firstOrNull { it.id == primaryId }
        if (primary == null) {
            val fb = event.pointers.firstOrNull() ?: return
            primaryId = fb.id; downX = fb.x; downY = fb.y; lastX = fb.x; lastY = fb.y
            lastMoveTimeMs = event.eventTimeMs; maxDistFromDown = 0f; emaSpeedDpS = 0f
            return
        }
        maxDistFromDown = maxOf(maxDistFromDown, hypot(primary.x - downX, primary.y - downY))
        val rawDx = primary.x - lastX; val rawDy = primary.y - lastY
        val dtMs = (event.eventTimeMs - lastMoveTimeMs).coerceAtLeast(1L)
        lastX = primary.x; lastY = primary.y; lastMoveTimeMs = event.eventTimeMs

        when (phase) {
            Phase.ONE_FINGER_MAYBE_TAP -> if (maxDistFromDown >= trackpadSlopPx) {
                phase = Phase.TRACKPAD_MOVE; emaSpeedDpS = 0f
            }
            Phase.TRACKPAD_TAP2_PENDING -> if (maxDistFromDown >= trackpadSlopPx) {
                deferredTap = null; phase = Phase.TRACKPAD_DRAGGING; emaSpeedDpS = 0f
                out.add(DesktopGestureAction.ButtonDown(1))
            }
            Phase.TRACKPAD_MOVE, Phase.TRACKPAD_DRAGGING -> if (rawDx != 0f || rawDy != 0f) {
                val (adx, ady) = accelerateTrackpadDelta(rawDx, rawDy, dtMs)
                out.add(DesktopGestureAction.MoveRelative(adx, ady))
            }
            Phase.DIRECT_MAYBE_TAP -> if (maxDistFromDown >= tapSlopPx) {
                lastDirectTap = null; phase = Phase.DIRECT_DRAGGING
                val (sdx, sdy) = toDesktop(downX, downY); val (cdx, cdy) = toDesktop(primary.x, primary.y)
                out.add(DesktopGestureAction.MoveAbsolute(sdx, sdy))
                out.add(DesktopGestureAction.ButtonDown(1))
                out.add(DesktopGestureAction.MoveAbsolute(cdx, cdy))
            }
            Phase.DIRECT_DRAGGING -> {
                val (cdx, cdy) = toDesktop(primary.x, primary.y)
                out.add(DesktopGestureAction.MoveAbsolute(cdx, cdy))
            }
            else -> Unit
        }
    }

    private fun handleTwoFingerMove(event: GestureEvent, hasLatchedModifiers: Boolean, out: MutableList<DesktopGestureAction>) {
        if (event.pointers.size < 2) return
        val p0 = event.pointers[0]; val p1 = event.pointers[1]
        val midX = (p0.x + p1.x) * 0.5f; val midY = (p0.y + p1.y) * 0.5f
        val span = hypot(p1.x - p0.x, p1.y - p0.y)
        val dMidX = midX - lastMidX; val dMidY = midY - lastMidY
        multiMaxMidDist = maxOf(multiMaxMidDist, hypot(midX - multiStartMidX, midY - multiStartMidY))

        if (phase == Phase.MULTI_UNDECIDED) {
            if (abs(span - initialSpan) > pinchDisambigPx) phase = Phase.MULTI_PINCH
            else if (multiMaxMidDist > tapSlopPx) phase = if (viewport.isZoomed) Phase.MULTI_PAN else Phase.MULTI_SCROLL
        }
        when (phase) {
            Phase.MULTI_PINCH -> if (lastSpan > 1f) {
                val factor = span / lastSpan
                if (factor.isFinite() && abs(factor - 1f) > 0.0005f) out.add(DesktopGestureAction.PinchZoom(factor, midX, midY))
            }
            Phase.MULTI_PAN -> if (dMidX != 0f || dMidY != 0f) out.add(DesktopGestureAction.ViewportPan(dMidX, dMidY))
            Phase.MULTI_SCROLL -> if (hasLatchedModifiers) {
                scrollAccumX = drainDiscreteScrollAxis(scrollAccumX + dMidX, scrollStepPx, config.naturalScroll, false, out)
                scrollAccumY = drainDiscreteScrollAxis(scrollAccumY + dMidY, scrollStepPx, config.naturalScroll, true, out)
            } else {
                smoothRemX += pixelsToSmoothScroll1000(dMidX, safeDensity, config.naturalScroll)
                smoothRemY += pixelsToSmoothScroll1000(dMidY, safeDensity, config.naturalScroll)
                val ix = smoothRemX.roundToInt(); val iy = smoothRemY.roundToInt()
                smoothRemX -= ix; smoothRemY -= iy
                if (ix != 0 || iy != 0) {
                    out.add(DesktopGestureAction.SmoothScroll(ix, iy)); scrollFling.record(event.eventTimeMs, ix, iy)
                }
            }
            else -> Unit
        }
        lastSpan = span; lastMidX = midX; lastMidY = midY
    }

    private fun handlePointerUp(event: GestureEvent, hasLatchedModifiers: Boolean) {
        if (phase == Phase.MULTI_SCROLL && event.pointers.size == 2 && !hasLatchedModifiers && !flingLaunchedForStroke) {
            flingLaunchedForStroke = true; scrollFling.startFling(event.eventTimeMs)
        }
        if (event.pointers.size >= 2 && event.actionIndex in event.pointers.indices) {
            val liftedId = event.pointers[event.actionIndex].id
            if (liftedId == primaryId) primaryId = event.pointers.firstOrNull { it.id != liftedId }?.id ?: -1
        }
    }

    private fun handleUp(event: GestureEvent, hasLatchedModifiers: Boolean, out: MutableList<DesktopGestureAction>) {
        val elapsed = event.eventTimeMs - downTimeMs
        val multiElapsed = event.eventTimeMs - multiStartTimeMs
        when (phase) {
            Phase.TRACKPAD_DRAGGING, Phase.DIRECT_DRAGGING -> out.add(DesktopGestureAction.ButtonUp(1))
            Phase.ONE_FINGER_MAYBE_TAP -> if (maxPointers == 1 && elapsed < TAP_MAX_DURATION_MS && maxDistFromDown < trackpadSlopPx) {
                if (config.trackpadZeroLatencyTap) out.add(DesktopGestureAction.Click(1))
                else { deferredTap = DeferredTap(event.eventTimeMs, downX, downY); out.add(DesktopGestureAction.FlushDeferredTap) }
            }
            Phase.TRACKPAD_TAP2_PENDING -> {
                deferredTap = null; out.add(DesktopGestureAction.Click(1))
                if (elapsed < TAP_MAX_DURATION_MS && maxDistFromDown < trackpadSlopPx) out.add(DesktopGestureAction.Click(1))
            }
            Phase.DIRECT_MAYBE_TAP -> {
                val maxTapMs = if (hasLatchedModifiers) MODIFIED_TAP_MAX_DURATION_MS else TAP_MAX_DURATION_MS
                if (maxPointers == 1 && maxDistFromDown < tapSlopPx && elapsed < maxTapMs) {
                    val snapped = lastDirectTap?.takeIf {
                        !hasLatchedModifiers &&
                            (event.eventTimeMs - it.upTimeMs) <= DIRECT_DOUBLE_TAP_WINDOW_MS &&
                            hypot(downX - it.screenX, downY - it.screenY) <= doubleTapSlopPx
                    }
                    val (dx, dy) = if (snapped != null) {
                        lastDirectTap = snapped.copy(upTimeMs = event.eventTimeMs)
                        snapped.desktopX to snapped.desktopY
                    } else {
                        val pos = toDesktop(downX, downY)
                        lastDirectTap = if (hasLatchedModifiers) null
                        else DirectTap(event.eventTimeMs, downX, downY, pos.first, pos.second)
                        pos
                    }
                    out.add(DesktopGestureAction.MoveAbsolute(dx, dy)); out.add(DesktopGestureAction.Click(1))
                } else lastDirectTap = null
            }
            Phase.MULTI_UNDECIDED -> if (
                maxPointers == 2 && multiElapsed < MULTI_TAP_MAX_DURATION_MS &&
                multiMaxMidDist < multiTapSlopPx && abs(lastSpan - initialSpan) <= pinchDisambigPx
            ) emitModeAwareClick(multiStartMidX, multiStartMidY, 3, out)
            Phase.MULTI_SCROLL -> if (!hasLatchedModifiers && !flingLaunchedForStroke) {
                flingLaunchedForStroke = true; scrollFling.startFling(event.eventTimeMs)
            }
            Phase.THREE_FINGER_MAYBE_TAP -> if (
                maxPointers == 3 && multiElapsed < MULTI_TAP_MAX_DURATION_MS && multiMaxMidDist < multiTapSlopPx
            ) when (config.threeFingerTapAction) {
                ThreeFingerTapAction.MIDDLE_CLICK -> emitModeAwareClick(multiStartMidX, multiStartMidY, 2, out)
                ThreeFingerTapAction.OPEN_HUD -> out.add(DesktopGestureAction.SummonHud)
                ThreeFingerTapAction.DISABLED -> Unit
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> {
                val withinSlop = event.pointers.all { p ->
                    val s = fourFingerStartPos[p.id] ?: return@all true
                    hypot(p.x - s.first, p.y - s.second) < multiTapSlopPx
                }
                if (maxPointers == 4 && multiElapsed < MULTI_TAP_MAX_DURATION_MS && withinSlop) out.add(DesktopGestureAction.SummonHud)
            }
            else -> Unit
        }
        fourFingerStartPos.clear()
        phase = Phase.IDLE; primaryId = -1; maxPointers = 0
        scrollAccumX = 0f; scrollAccumY = 0f; smoothRemX = 0f; smoothRemY = 0f; flingLaunchedForStroke = false
    }

    private fun emitModeAwareClick(sx: Float, sy: Float, button: Int, out: MutableList<DesktopGestureAction>) {
        if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
            if (!isInsideDesktop(sx, sy)) return
            val (dx, dy) = toDesktop(sx, sy)
            out.add(DesktopGestureAction.MoveAbsolute(dx, dy))
        }
        out.add(DesktopGestureAction.Click(button))
    }

    private fun accelerateTrackpadDelta(dxPx: Float, dyPx: Float, dtMs: Long): Pair<Float, Float> {
        val dt = dtMs.coerceIn(MIN_ACCEL_DT_MS, 64L)
        val distDp = hypot(dxPx, dyPx) / safeDensity
        val instSpeedDpS = distDp / (dt / 1000f)
        val alpha = dt.toFloat() / (dt.toFloat() + ACCEL_EMA_TAU_MS)
        emaSpeedDpS += alpha * (instSpeedDpS - emaSpeedDpS)
        val t = ((emaSpeedDpS - ACCEL_MIN_SPEED_DP_S) / (ACCEL_MAX_SPEED_DP_S - ACCEL_MIN_SPEED_DP_S)).coerceIn(0f, 1f)
        val gain = (ACCEL_MIN_GAIN + (ACCEL_MAX_GAIN - ACCEL_MIN_GAIN) * t * t * (3f - 2f * t)) *
            config.sensitivity.coerceIn(0.25f, 3.0f)
        val (scaleX, scaleY) = ViewportTransform.desktopPixelsPerScreenPixel(desktopW, desktopH, viewW, viewH, viewport)
        return (dxPx * gain * scaleX) to (dyPx * gain * scaleY)
    }

    private fun isInsideDesktop(sx: Float, sy: Float): Boolean =
        ViewportTransform.isInsideDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport, tapSlopPx)

    private fun toDesktop(sx: Float, sy: Float): Pair<Int, Int> =
        ViewportTransform.screenToDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport)

    private fun centroid(pointers: List<GesturePointer>): Pair<Float, Float> {
        if (pointers.isEmpty()) return 0f to 0f
        var sx = 0f; var sy = 0f; for (p in pointers) { sx += p.x; sy += p.y }
        val inv = 1f / pointers.size; return (sx * inv) to (sy * inv)
    }

    companion object {
        const val TAP_SLOP_DP = 12f
        const val TRACKPAD_SLOP_DP = 8f
        const val DOUBLE_TAP_SLOP_DP = 24f
        const val MULTI_TAP_SLOP_DP = 20f
        const val PINCH_DISAMBIG_DP = 18f
        const val SCROLL_STEP_DP = 14f
        const val TAP_MAX_DURATION_MS = 200L
        const val MODIFIED_TAP_MAX_DURATION_MS = DesktopNativeTouchEngine.MODIFIED_TAP_MAX_DURATION_MS
        const val DEFERRED_TAP_WINDOW_MS = 130L
        const val DIRECT_DOUBLE_TAP_WINDOW_MS = 250L
        const val LONG_PRESS_MS = 450L
        const val MULTI_TAP_MAX_DURATION_MS = 260L
        const val ACCEL_MIN_GAIN = 0.75f
        const val ACCEL_MAX_GAIN = 1.90f
        private const val ACCEL_MIN_SPEED_DP_S = 120f
        private const val ACCEL_MAX_SPEED_DP_S = 1050f
        private const val ACCEL_EMA_TAU_MS = 35f
        private const val MIN_ACCEL_DT_MS = 4L

        fun isPeripheralMotionEvent(event: MotionEvent): Boolean =
            io.github.beingnoability.aegisbox.ui.workspace.isPeripheralMotionEvent(event)

        fun mapPeripheralMotionEvent(
            event: MotionEvent, desktopW: Int, desktopH: Int, viewW: Int, viewH: Int,
            viewport: DesktopViewportState = DesktopViewportState(),
        ): List<DesktopGestureAction> =
            io.github.beingnoability.aegisbox.ui.workspace.mapPeripheralMotionEvent(
                event, desktopW, desktopH, viewW, viewH, viewport,
            )

        fun mapPeripheralPointerEvent(
            event: PeripheralPointerEvent, desktopW: Int, desktopH: Int, viewW: Int, viewH: Int,
            viewport: DesktopViewportState = DesktopViewportState(),
        ): List<DesktopGestureAction> =
            io.github.beingnoability.aegisbox.ui.workspace.mapPeripheralPointerEvent(
                event, desktopW, desktopH, viewW, viewH, viewport,
            )
    }
}
