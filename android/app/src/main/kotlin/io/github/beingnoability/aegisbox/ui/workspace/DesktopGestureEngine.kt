package io.github.beingnoability.aegisbox.ui.workspace

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure-Kotlin dual-mode remote-desktop touch gesture state machine (100% JVM unit-testable).
 *
 * Implements Trackpad (velocity-accelerated relative movement, 130ms double-tap-drag without
 * titlebar double-click maximize, 450ms long-press right-click) and Direct Touch (zero left-click
 * on `ACTION_DOWN`, 0ms tap, 250ms/24dp double-tap snap, drag from original point, 450ms right-click),
 * plus shared 2-finger right-click / 2D wheel / zoomed pan / pinch zoom, 3-finger stationary
 * middle-click or HUD summon (never binding 3-finger swipe to avoid OEM 3-finger screenshot
 * gestures), and 4-finger stationary tap HUD summon.
 */
class DesktopGestureEngine(
    density: Float = 1.0f,
    var config: DesktopGestureConfig = DesktopGestureConfig(),
) {
    private enum class Phase {
        IDLE, ONE_FINGER_MAYBE_TAP, TRACKPAD_MOVE, TRACKPAD_TAP2_PENDING,
        TRACKPAD_DRAGGING, DIRECT_DRAGGING, LONG_PRESS_FIRED,
        MULTI_UNDECIDED, MULTI_SCROLL, MULTI_PAN, MULTI_PINCH,
        THREE_FINGER_MAYBE_TAP, THREE_FINGER_IGNORED, FOUR_FINGER_MAYBE_TAP,
    }

    private data class DeferredTap(val upTimeMs: Long, val x: Float, val y: Float)
    private data class LastDirectTap(val upTimeMs: Long, val screenX: Float, val screenY: Float, val deskX: Int, val deskY: Int)

    private val safeDensity = density.coerceAtLeast(0.5f)
    private val tapSlopPx = TAP_SLOP_DP * safeDensity
    private val trackpadSlopPx = TRACKPAD_SLOP_DP * safeDensity
    private val doubleTapSlopPx = DOUBLE_TAP_SLOP_DP * safeDensity
    private val multiTapSlopPx = MULTI_TAP_SLOP_DP * safeDensity
    private val pinchDisambigPx = PINCH_DISAMBIG_DP * safeDensity
    private val scrollStepPx = SCROLL_STEP_DP * safeDensity

    private var desktopW = 1280
    private var desktopH = 720
    private var viewW = 1280
    private var viewH = 720
    private var viewport = DesktopViewportState()

    private var phase = Phase.IDLE
    private var primaryId = -1
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var lastMoveTimeMs = 0L
    private var maxDistFromDown = 0f
    private var directDownInsideDesktop = true

    private var deferredTap: DeferredTap? = null
    private var lastDirectTap: LastDirectTap? = null

    private var maxPointers = 0
    private var multiStartTimeMs = 0L
    private var multiStartMidX = 0f
    private var multiStartMidY = 0f
    private var lastMidX = 0f
    private var lastMidY = 0f
    private var multiMaxMidDist = 0f
    private var initialSpan = 0f
    private var lastSpan = 0f
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private val fourFingerStartPos = HashMap<Int, Pair<Float, Float>>(4)

    val hasPendingLongPress: Boolean
        get() = phase == Phase.ONE_FINGER_MAYBE_TAP &&
            (config.mode != DesktopInputMode.DIRECT_TOUCH || directDownInsideDesktop)
    val hasPendingDeferredTap: Boolean get() = deferredTap != null

    fun updateViewport(
        desktopWidth: Int,
        desktopHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        viewportState: DesktopViewportState = viewport,
    ) {
        desktopW = desktopWidth.coerceAtLeast(1)
        desktopH = desktopHeight.coerceAtLeast(1)
        viewW = viewWidth.coerceAtLeast(1)
        viewH = viewHeight.coerceAtLeast(1)
        viewport = viewportState
    }

    fun reset(): List<DesktopGestureAction> {
        val actions = if (phase == Phase.TRACKPAD_DRAGGING || phase == Phase.DIRECT_DRAGGING) {
            listOf(DesktopGestureAction.ButtonUp(1))
        } else {
            emptyList()
        }
        phase = Phase.IDLE
        primaryId = -1
        maxPointers = 0
        directDownInsideDesktop = true
        deferredTap = null
        scrollAccumX = 0f
        scrollAccumY = 0f
        fourFingerStartPos.clear()
        return actions
    }

    fun onDeferredTapTimeout(nowMs: Long): List<DesktopGestureAction> {
        val pending = deferredTap ?: return emptyList()
        if (nowMs - pending.upTimeMs < DEFERRED_TAP_WINDOW_MS) return emptyList()
        if (phase == Phase.TRACKPAD_TAP2_PENDING) return emptyList()
        deferredTap = null
        return listOf(DesktopGestureAction.Click(1))
    }

    fun onLongPressTimeout(nowMs: Long): List<DesktopGestureAction> {
        if (phase != Phase.ONE_FINGER_MAYBE_TAP) return emptyList()
        if (config.mode == DesktopInputMode.DIRECT_TOUCH && !directDownInsideDesktop) return emptyList()
        if (nowMs - downTimeMs < LONG_PRESS_MS || maxDistFromDown >= activeTapSlopPx()) return emptyList()
        phase = Phase.LONG_PRESS_FIRED
        return if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
            val (dx, dy) = mapToDesktop(downX, downY)
            listOf(
                DesktopGestureAction.LongPressFeedback(downX, downY),
                DesktopGestureAction.MoveAbsolute(dx, dy),
                DesktopGestureAction.Click(3),
            )
        } else {
            listOf(DesktopGestureAction.LongPressFeedback(downX, downY), DesktopGestureAction.Click(3))
        }
    }

    fun onEvent(event: GestureEvent): List<DesktopGestureAction> {
        val out = mutableListOf<DesktopGestureAction>()
        when (event.type) {
            GestureEventType.DOWN -> handleDown(event, out)
            GestureEventType.POINTER_DOWN -> handlePointerDown(event, out)
            GestureEventType.MOVE -> handleMove(event, out)
            GestureEventType.POINTER_UP -> handlePointerUp(event)
            GestureEventType.UP -> handleUp(event, out)
            GestureEventType.CANCEL -> out.addAll(reset())
        }
        return out
    }

    private fun handleDown(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val p = event.pointers.firstOrNull() ?: return
        primaryId = p.id
        downX = p.x; downY = p.y
        lastX = p.x; lastY = p.y
        downTimeMs = event.eventTimeMs
        lastMoveTimeMs = event.eventTimeMs
        maxDistFromDown = 0f
        maxPointers = 1
        scrollAccumX = 0f; scrollAccumY = 0f
        fourFingerStartPos.clear()
        directDownInsideDesktop = if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
            isInsideDesktopWithSlop(p.x, p.y)
        } else {
            true
        }

        val pending = deferredTap
        if (pending != null && config.mode == DesktopInputMode.TRACKPAD) {
            val withinTime = (event.eventTimeMs - pending.upTimeMs) <= DEFERRED_TAP_WINDOW_MS
            val withinDist = hypot(p.x - pending.x, p.y - pending.y) <= doubleTapSlopPx
            if (withinTime && withinDist) {
                phase = Phase.TRACKPAD_TAP2_PENDING
                return
            }
            deferredTap = null
            out.add(DesktopGestureAction.Click(1))
        } else if (pending != null) {
            deferredTap = null
        }
        phase = Phase.ONE_FINGER_MAYBE_TAP
    }

    private fun handlePointerDown(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val count = event.pointers.size
        if (phase == Phase.TRACKPAD_DRAGGING || phase == Phase.DIRECT_DRAGGING) {
            out.add(DesktopGestureAction.ButtonUp(1))
        }
        if (phase == Phase.TRACKPAD_TAP2_PENDING) deferredTap = null
        if (count > maxPointers) maxPointers = count
        if (count >= 5) {
            fourFingerStartPos.clear()
            phase = Phase.IDLE
        } else if (count == 4) {
            val eligiblePrior = when (phase) {
                Phase.THREE_FINGER_MAYBE_TAP ->
                    (event.eventTimeMs - multiStartTimeMs) < MULTI_TAP_MAX_DURATION_MS &&
                        multiMaxMidDist < multiTapSlopPx
                Phase.MULTI_UNDECIDED, Phase.ONE_FINGER_MAYBE_TAP, Phase.TRACKPAD_TAP2_PENDING -> true
                else -> false
            }
            if (maxPointers == 4 && eligiblePrior) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs
                multiStartMidX = cx; multiStartMidY = cy
                lastMidX = cx; lastMidY = cy
                multiMaxMidDist = 0f
                fourFingerStartPos.clear()
                for (p in event.pointers) fourFingerStartPos[p.id] = p.x to p.y
                phase = Phase.FOUR_FINGER_MAYBE_TAP
            } else {
                fourFingerStartPos.clear()
                phase = Phase.IDLE
            }
        } else if (count == 3) {
            if (maxPointers == 3) {
                val (cx, cy) = centroid(event.pointers)
                multiStartTimeMs = event.eventTimeMs
                multiStartMidX = cx; multiStartMidY = cy
                lastMidX = cx; lastMidY = cy
                multiMaxMidDist = 0f
                phase = Phase.THREE_FINGER_MAYBE_TAP
            } else {
                fourFingerStartPos.clear()
                phase = Phase.IDLE
            }
        } else if (count == 2 && maxPointers == 2) {
            val p0 = event.pointers[0]
            val p1 = event.pointers[1]
            val midX = (p0.x + p1.x) * 0.5f
            val midY = (p0.y + p1.y) * 0.5f
            val span = hypot(p1.x - p0.x, p1.y - p0.y)
            multiStartTimeMs = event.eventTimeMs
            multiStartMidX = midX; multiStartMidY = midY
            lastMidX = midX; lastMidY = midY
            multiMaxMidDist = 0f
            initialSpan = span; lastSpan = span
            scrollAccumX = 0f; scrollAccumY = 0f
            phase = Phase.MULTI_UNDECIDED
        }
    }

    private fun handleMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        when (phase) {
            Phase.ONE_FINGER_MAYBE_TAP, Phase.TRACKPAD_MOVE, Phase.TRACKPAD_TAP2_PENDING,
            Phase.TRACKPAD_DRAGGING, Phase.DIRECT_DRAGGING -> handleSingleFingerMove(event, out)
            Phase.MULTI_UNDECIDED, Phase.MULTI_SCROLL, Phase.MULTI_PAN, Phase.MULTI_PINCH ->
                handleTwoFingerMove(event, out)
            Phase.THREE_FINGER_MAYBE_TAP -> if (event.pointers.size >= 3) {
                val (cx, cy) = centroid(event.pointers)
                multiMaxMidDist = maxOf(multiMaxMidDist, hypot(cx - multiStartMidX, cy - multiStartMidY))
                if (multiMaxMidDist >= multiTapSlopPx) phase = Phase.THREE_FINGER_IGNORED
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> {
                val timedOut = (event.eventTimeMs - multiStartTimeMs) >= MULTI_TAP_MAX_DURATION_MS
                val movedPastSlop = event.pointers.any { p ->
                    val start = fourFingerStartPos[p.id] ?: return@any false
                    hypot(p.x - start.first, p.y - start.second) >= multiTapSlopPx
                }
                if (timedOut || movedPastSlop) {
                    fourFingerStartPos.clear()
                    phase = Phase.IDLE
                }
            }
            else -> Unit
        }
    }

    private fun handleSingleFingerMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val primary = event.pointers.firstOrNull { it.id == primaryId }
        if (primary == null) {
            val fallback = event.pointers.firstOrNull() ?: return
            primaryId = fallback.id
            downX = fallback.x; downY = fallback.y
            lastX = fallback.x; lastY = fallback.y
            lastMoveTimeMs = event.eventTimeMs
            maxDistFromDown = 0f
            if (phase == Phase.ONE_FINGER_MAYBE_TAP) {
                directDownInsideDesktop = config.mode != DesktopInputMode.DIRECT_TOUCH ||
                    isInsideDesktopWithSlop(fallback.x, fallback.y)
            }
            return
        }
        val p = primary
        maxDistFromDown = maxOf(maxDistFromDown, hypot(p.x - downX, p.y - downY))
        val rawDx = p.x - lastX
        val rawDy = p.y - lastY
        val dtMs = (event.eventTimeMs - lastMoveTimeMs).coerceAtLeast(1L)
        lastX = p.x; lastY = p.y; lastMoveTimeMs = event.eventTimeMs

        if (config.mode == DesktopInputMode.TRACKPAD) {
            when (phase) {
                Phase.ONE_FINGER_MAYBE_TAP -> if (maxDistFromDown >= activeTapSlopPx()) {
                    phase = Phase.TRACKPAD_MOVE
                    if (rawDx != 0f || rawDy != 0f) {
                        val (adx, ady) = accelerateTrackpadDelta(rawDx, rawDy, dtMs)
                        out.add(DesktopGestureAction.MoveRelative(adx, ady))
                    }
                }
                Phase.TRACKPAD_TAP2_PENDING -> if (maxDistFromDown >= activeTapSlopPx()) {
                    deferredTap = null
                    phase = Phase.TRACKPAD_DRAGGING
                    out.add(DesktopGestureAction.ButtonDown(1))
                    if (rawDx != 0f || rawDy != 0f) {
                        val (adx, ady) = accelerateTrackpadDelta(rawDx, rawDy, dtMs)
                        out.add(DesktopGestureAction.MoveRelative(adx, ady))
                    }
                }
                Phase.TRACKPAD_MOVE, Phase.TRACKPAD_DRAGGING -> if (rawDx != 0f || rawDy != 0f) {
                    val (adx, ady) = accelerateTrackpadDelta(rawDx, rawDy, dtMs)
                    out.add(DesktopGestureAction.MoveRelative(adx, ady))
                }
                else -> Unit
            }
        } else {
            when (phase) {
                Phase.ONE_FINGER_MAYBE_TAP -> if (directDownInsideDesktop && maxDistFromDown >= activeTapSlopPx()) {
                    phase = Phase.DIRECT_DRAGGING
                    val (startDx, startDy) = mapToDesktop(downX, downY)
                    val (curDx, curDy) = mapToDesktop(p.x, p.y)
                    out.add(DesktopGestureAction.MoveAbsolute(startDx, startDy))
                    out.add(DesktopGestureAction.ButtonDown(1))
                    if (curDx != startDx || curDy != startDy) out.add(DesktopGestureAction.MoveAbsolute(curDx, curDy))
                }
                Phase.DIRECT_DRAGGING -> {
                    val (curDx, curDy) = mapToDesktop(p.x, p.y)
                    out.add(DesktopGestureAction.MoveAbsolute(curDx, curDy))
                }
                else -> Unit
            }
        }
    }

    private fun handleTwoFingerMove(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        if (event.pointers.size < 2) return
        val p0 = event.pointers[0]
        val p1 = event.pointers[1]
        val midX = (p0.x + p1.x) * 0.5f
        val midY = (p0.y + p1.y) * 0.5f
        val span = hypot(p1.x - p0.x, p1.y - p0.y)
        val dMidX = midX - lastMidX
        val dMidY = midY - lastMidY
        multiMaxMidDist = maxOf(multiMaxMidDist, hypot(midX - multiStartMidX, midY - multiStartMidY))

        if (phase == Phase.MULTI_UNDECIDED) {
            if (abs(span - initialSpan) > pinchDisambigPx) {
                phase = Phase.MULTI_PINCH
            } else if (multiMaxMidDist > tapSlopPx) {
                phase = if (viewport.isZoomed) Phase.MULTI_PAN else Phase.MULTI_SCROLL
            }
        }

        when (phase) {
            Phase.MULTI_PINCH -> if (lastSpan > 1f) {
                val factor = span / lastSpan
                if (factor.isFinite() && abs(factor - 1f) > 0.0005f) {
                    out.add(DesktopGestureAction.PinchZoom(factor, midX, midY))
                }
            }
            Phase.MULTI_PAN -> if (dMidX != 0f || dMidY != 0f) out.add(DesktopGestureAction.ViewportPan(dMidX, dMidY))
            Phase.MULTI_SCROLL -> {
                scrollAccumX += dMidX
                scrollAccumY += dMidY
                scrollAccumY = drainScrollAxis(scrollAccumY, isVertical = true, out)
                scrollAccumX = drainScrollAxis(scrollAccumX, isVertical = false, out)
            }
            else -> Unit
        }
        lastSpan = span; lastMidX = midX; lastMidY = midY
    }

    private fun drainScrollAxis(accum: Float, isVertical: Boolean, out: MutableList<DesktopGestureAction>): Float {
        var rem = accum
        while (abs(rem) >= scrollStepPx) {
            val pos = rem > 0f
            val btn = if (isVertical) {
                if (config.naturalScroll) (if (pos) 4 else 5) else (if (pos) 5 else 4)
            } else {
                if (config.naturalScroll) (if (pos) 6 else 7) else (if (pos) 7 else 6)
            }
            out.add(DesktopGestureAction.Scroll(btn))
            rem += if (pos) -scrollStepPx else scrollStepPx
        }
        return rem
    }

    private fun handlePointerUp(event: GestureEvent) {
        if (event.pointers.size >= 2 && event.actionIndex in event.pointers.indices) {
            val liftedId = event.pointers[event.actionIndex].id
            if (liftedId == primaryId) {
                primaryId = event.pointers.firstOrNull { it.id != liftedId }?.id ?: -1
            }
        }
    }

    private fun handleUp(event: GestureEvent, out: MutableList<DesktopGestureAction>) {
        val elapsed = event.eventTimeMs - downTimeMs
        val multiElapsed = event.eventTimeMs - multiStartTimeMs
        when (phase) {
            Phase.TRACKPAD_DRAGGING, Phase.DIRECT_DRAGGING -> out.add(DesktopGestureAction.ButtonUp(1))
            Phase.ONE_FINGER_MAYBE_TAP -> if (maxPointers == 1 && elapsed < TAP_MAX_DURATION_MS && maxDistFromDown < activeTapSlopPx()) {
                if (config.mode == DesktopInputMode.TRACKPAD) {
                    if (config.trackpadZeroLatencyTap) {
                        out.add(DesktopGestureAction.Click(1))
                    } else {
                        deferredTap = DeferredTap(event.eventTimeMs, downX, downY)
                        out.add(DesktopGestureAction.FlushDeferredTap)
                    }
                } else if (directDownInsideDesktop) {
                    val prev = lastDirectTap
                    val (dx, dy) = if (prev != null &&
                        (event.eventTimeMs - prev.upTimeMs) < DIRECT_DOUBLE_TAP_WINDOW_MS &&
                        hypot(downX - prev.screenX, downY - prev.screenY) <= doubleTapSlopPx
                    ) {
                        prev.deskX to prev.deskY
                    } else {
                        mapToDesktop(downX, downY)
                    }
                    lastDirectTap = LastDirectTap(event.eventTimeMs, downX, downY, dx, dy)
                    out.add(DesktopGestureAction.MoveAbsolute(dx, dy))
                    out.add(DesktopGestureAction.Click(1))
                }
            }
            Phase.TRACKPAD_TAP2_PENDING -> {
                deferredTap = null
                out.add(DesktopGestureAction.Click(1))
                if (elapsed < TAP_MAX_DURATION_MS && maxDistFromDown < activeTapSlopPx()) {
                    out.add(DesktopGestureAction.Click(1))
                }
            }
            Phase.MULTI_UNDECIDED -> if (maxPointers == 2 &&
                multiElapsed < MULTI_TAP_MAX_DURATION_MS &&
                multiMaxMidDist < multiTapSlopPx &&
                abs(lastSpan - initialSpan) <= pinchDisambigPx
            ) {
                if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
                    if (isInsideDesktopWithSlop(multiStartMidX, multiStartMidY)) {
                        val (dx, dy) = mapToDesktop(multiStartMidX, multiStartMidY)
                        out.add(DesktopGestureAction.MoveAbsolute(dx, dy))
                        out.add(DesktopGestureAction.Click(3))
                    }
                } else {
                    out.add(DesktopGestureAction.Click(3))
                }
            }
            Phase.THREE_FINGER_MAYBE_TAP -> if (maxPointers == 3 &&
                multiElapsed < MULTI_TAP_MAX_DURATION_MS &&
                multiMaxMidDist < multiTapSlopPx
            ) {
                when (config.threeFingerTapAction) {
                    ThreeFingerTapAction.MIDDLE_CLICK -> {
                        if (config.mode == DesktopInputMode.DIRECT_TOUCH) {
                            if (isInsideDesktopWithSlop(multiStartMidX, multiStartMidY)) {
                                val (dx, dy) = mapToDesktop(multiStartMidX, multiStartMidY)
                                out.add(DesktopGestureAction.MoveAbsolute(dx, dy))
                                out.add(DesktopGestureAction.Click(2))
                            }
                        } else {
                            out.add(DesktopGestureAction.Click(2))
                        }
                    }
                    ThreeFingerTapAction.OPEN_HUD -> out.add(DesktopGestureAction.SummonHud)
                    ThreeFingerTapAction.DISABLED -> Unit
                }
            }
            Phase.FOUR_FINGER_MAYBE_TAP -> {
                val withinSlop = event.pointers.all { p ->
                    val start = fourFingerStartPos[p.id] ?: return@all true
                    hypot(p.x - start.first, p.y - start.second) < multiTapSlopPx
                }
                if (maxPointers == 4 &&
                    multiElapsed < MULTI_TAP_MAX_DURATION_MS &&
                    withinSlop
                ) {
                    out.add(DesktopGestureAction.SummonHud)
                }
            }
            else -> Unit
        }
        fourFingerStartPos.clear()
        phase = Phase.IDLE; primaryId = -1; maxPointers = 0; directDownInsideDesktop = true; scrollAccumX = 0f; scrollAccumY = 0f
    }

    private fun isInsideDesktopWithSlop(sx: Float, sy: Float): Boolean =
        ViewportTransform.isInsideDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport, activeTapSlopPx())

    private fun activeTapSlopPx(): Float =
        if (config.mode == DesktopInputMode.TRACKPAD) trackpadSlopPx else tapSlopPx

    private fun accelerateTrackpadDelta(dxPx: Float, dyPx: Float, dtMs: Long): Pair<Float, Float> {
        val distDp = hypot(dxPx, dyPx) / safeDensity
        val speedDpPerSec = distDp / (dtMs.coerceIn(MIN_ACCEL_DT_MS, 100L) / 1000f)
        val t = ((speedDpPerSec - ACCEL_MIN_SPEED_DP_S) / (ACCEL_MAX_SPEED_DP_S - ACCEL_MIN_SPEED_DP_S)).coerceIn(0f, 1f)
        val gain = (ACCEL_MIN_GAIN + (ACCEL_MAX_GAIN - ACCEL_MIN_GAIN) * t * t * (3f - 2f * t)) *
            config.sensitivity.coerceIn(0.25f, 3.0f)
        return (dxPx * gain) to (dyPx * gain)
    }

    private fun mapToDesktop(sx: Float, sy: Float): Pair<Int, Int> =
        ViewportTransform.screenToDesktop(sx, sy, desktopW, desktopH, viewW, viewH, viewport)

    private fun centroid(pointers: List<GesturePointer>): Pair<Float, Float> {
        if (pointers.isEmpty()) return 0f to 0f
        var sx = 0f; var sy = 0f
        for (p in pointers) { sx += p.x; sy += p.y }
        val inv = 1f / pointers.size
        return (sx * inv) to (sy * inv)
    }

    companion object {
        const val TAP_SLOP_DP = 12f
        const val TRACKPAD_SLOP_DP = 8f
        const val DOUBLE_TAP_SLOP_DP = 24f
        const val MULTI_TAP_SLOP_DP = 20f
        const val PINCH_DISAMBIG_DP = 18f
        const val SCROLL_STEP_DP = 14f
        const val TAP_MAX_DURATION_MS = 200L
        const val DEFERRED_TAP_WINDOW_MS = 130L
        const val DIRECT_DOUBLE_TAP_WINDOW_MS = 250L
        const val LONG_PRESS_MS = 450L
        const val MULTI_TAP_MAX_DURATION_MS = 260L
        const val ACCEL_MIN_GAIN = 0.60f
        const val ACCEL_MAX_GAIN = 2.50f
        private const val ACCEL_MIN_SPEED_DP_S = 60f
        private const val ACCEL_MAX_SPEED_DP_S = 700f
        private const val MIN_ACCEL_DT_MS = 4L

        fun isPeripheralMotionEvent(event: MotionEvent): Boolean =
            io.github.beingnoability.aegisbox.ui.workspace.isPeripheralMotionEvent(event)

        fun mapPeripheralMotionEvent(
            event: MotionEvent,
            desktopW: Int,
            desktopH: Int,
            viewW: Int,
            viewH: Int,
            viewport: DesktopViewportState = DesktopViewportState(),
        ): List<DesktopGestureAction> =
            io.github.beingnoability.aegisbox.ui.workspace.mapPeripheralMotionEvent(
                event, desktopW, desktopH, viewW, viewH, viewport,
            )

        fun mapPeripheralPointerEvent(
            event: PeripheralPointerEvent,
            desktopW: Int,
            desktopH: Int,
            viewW: Int,
            viewH: Int,
            viewport: DesktopViewportState = DesktopViewportState(),
        ): List<DesktopGestureAction> =
            io.github.beingnoability.aegisbox.ui.workspace.mapPeripheralPointerEvent(
                event, desktopW, desktopH, viewW, viewH, viewport,
            )
    }
}
