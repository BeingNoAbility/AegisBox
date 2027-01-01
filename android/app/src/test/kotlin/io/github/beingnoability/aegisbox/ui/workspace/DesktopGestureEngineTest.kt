package io.github.beingnoability.aegisbox.ui.workspace

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DesktopGestureEngineTest {

    private fun ev(
        type: GestureEventType,
        t: Long,
        vararg pts: Triple<Int, Float, Float>,
        actionIndex: Int = 0,
    ): GestureEvent = GestureEvent(type, t, pts.map { GesturePointer(it.first, it.second, it.third) }, actionIndex)

    private fun newEngine(
        mode: DesktopInputMode = DesktopInputMode.TRACKPAD,
        density: Float = 1.0f,
        sensitivity: Float = 1.0f,
        naturalScroll: Boolean = true,
        zeroLatencyTap: Boolean = false,
        threeFinger: ThreeFingerTapAction = ThreeFingerTapAction.MIDDLE_CLICK,
        zoom: Float = 1.0f,
    ): DesktopGestureEngine = DesktopGestureEngine(
        density = density,
        config = DesktopGestureConfig(mode, sensitivity, naturalScroll, zeroLatencyTap, threeFinger),
    ).apply { updateViewport(2000, 1000, 2000, 1000, DesktopViewportState(zoom = zoom)) }

    /* ==================== Trackpad Mode Tests ==================== */

    @Test
    fun trackpadVelocityAccelerationScalesSlowPrecisionAndFastSweep() {
        assertEquals(0.75f, DesktopGestureEngine.ACCEL_MIN_GAIN, 0.001f)
        assertEquals(1.90f, DesktopGestureEngine.ACCEL_MAX_GAIN, 0.001f)
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 1.0f, sensitivity = 1.0f)

        // Break slop first -> zero-emission slop-exit re-anchor
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 100f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 50, Triple(0, 120f, 100f))).isEmpty())

        // Slow micro move: 2px over 100ms = 20 dp/s (<120 dp/s) -> 0.75x min gain
        val slow = engine.onEvent(ev(GestureEventType.MOVE, 150, Triple(0, 122f, 100f)))
        val slowMove = slow.single() as DesktopGestureAction.MoveRelative
        assertEquals(2f * DesktopGestureEngine.ACCEL_MIN_GAIN, slowMove.dx, 0.05f)

        // Fast sweep: 40px over 16ms = 2500 dp/s -> EMA ramps smoothly on frame 1, saturates at 1.90x
        val ramp = engine.onEvent(ev(GestureEventType.MOVE, 166, Triple(0, 162f, 100f)))
        val rampMove = ramp.single() as DesktopGestureAction.MoveRelative
        assertTrue(
            "First fast frame should EMA-ramp between min and max gain (got dx=${rampMove.dx})",
            rampMove.dx > 40f * DesktopGestureEngine.ACCEL_MIN_GAIN &&
                rampMove.dx < 40f * DesktopGestureEngine.ACCEL_MAX_GAIN,
        )
        engine.onEvent(ev(GestureEventType.MOVE, 182, Triple(0, 202f, 100f)))
        val fast = engine.onEvent(ev(GestureEventType.MOVE, 198, Triple(0, 242f, 100f)))
        val fastMove = fast.single() as DesktopGestureAction.MoveRelative
        assertEquals(40f * DesktopGestureEngine.ACCEL_MAX_GAIN, fastMove.dx, 0.1f)

        // Sensitivity multiplier applies linearly
        engine.config = engine.config.copy(sensitivity = 1.5f)
        val scaled = engine.onEvent(ev(GestureEventType.MOVE, 214, Triple(0, 282f, 100f)))
        val scaledMove = scaled.single() as DesktopGestureAction.MoveRelative
        assertEquals(40f * DesktopGestureEngine.ACCEL_MAX_GAIN * 1.5f, scaledMove.dx, 0.1f)
    }

    @Test
    fun trackpadNormalizesScaleAt200PercentAndPreventsLandingSwipeJump() {
        val scale1x = ViewportTransform.desktopPixelsPerScreenPixel(1240, 558, 2480, 1116, DesktopViewportState())
        assertEquals(0.5f, scale1x.first, 0.001f)
        assertEquals(0.5f, scale1x.second, 0.001f)
        val scale2x = ViewportTransform.desktopPixelsPerScreenPixel(1240, 558, 2480, 1116, DesktopViewportState(zoom = 2.0f))
        assertEquals(0.25f, scale2x.first, 0.001f)
        assertEquals(0.25f, scale2x.second, 0.001f)
        assertEquals(0.125f, ViewportTransform.desktopPixelsPerScreenPixel(100, 100, 2000, 2000, DesktopViewportState()).first, 0.001f)
        assertEquals(2.5f, ViewportTransform.desktopPixelsPerScreenPixel(4000, 4000, 1000, 1000, DesktopViewportState()).first, 0.001f)

        val engine = DesktopGestureEngine(
            density = 2.55f,
            config = DesktopGestureConfig(mode = DesktopInputMode.TRACKPAD, sensitivity = 1.0f),
        ).apply {
            updateViewport(1240, 558, 2480, 1116, DesktopViewportState(zoom = 1.0f))
        }

        // Fast 100px / 30ms landing-while-sliding swipe: ZERO movement on slop-exit frame (25px >= 20.4px)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 200f, 400f))).isEmpty())
        assertTrue(
            "Slop-exit frame must emit ZERO MoveRelative",
            engine.onEvent(ev(GestureEventType.MOVE, 8, Triple(0, 225f, 400f))).isEmpty(),
        )
        var fastDesktopDx = 0f
        for ((t, x) in listOf(15L to 250f, 23L to 275f, 30L to 300f)) {
            val move = engine.onEvent(ev(GestureEventType.MOVE, t, Triple(0, x, 400f)))
                .single() as DesktopGestureAction.MoveRelative
            fastDesktopDx += move.dx
            assertEquals(0f, move.dy, 0.001f)
        }
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 38, Triple(0, 300f, 400f))).isEmpty())
        assertTrue(
            "Fast 100px/30ms swipe at 200% display scale must stay calm (<160px desktop / <320px screen), got $fastDesktopDx",
            fastDesktopDx > 15f && fastDesktopDx < 160f,
        )

        // Slow 100px / 400ms swipe (20 x 5px every 20ms) gives crisp 0.75x * 0.5x = 0.375 desktop-px/screen-px precision
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 200f, 400f))).isEmpty())
        var slowDesktopDx = 0f
        for (step in 1..20) {
            val actions = engine.onEvent(ev(GestureEventType.MOVE, 500L + step * 20L, Triple(0, 200f + step * 5f, 400f)))
            if (step <= 5) {
                assertTrue("Step $step (<=25px slop-exit) must emit zero movement, got $actions", actions.isEmpty())
            } else {
                val move = actions.single() as DesktopGestureAction.MoveRelative
                assertEquals(5f * 0.5f * DesktopGestureEngine.ACCEL_MIN_GAIN, move.dx, 0.1f)
                slowDesktopDx += move.dx
            }
        }
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 920, Triple(0, 300f, 400f))).isEmpty())
        assertEquals(75f * 0.5f * DesktopGestureEngine.ACCEL_MIN_GAIN, slowDesktopDx, 0.5f)
        assertTrue("Slow precision sweep ($slowDesktopDx) must travel less than fast sweep ($fastDesktopDx)", slowDesktopDx < fastDesktopDx)
    }

    @Test
    fun trackpadDoubleTapDragCancelsDeferredClickToPreventTitlebarMaximize() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD)

        // Tap-1 (<200ms, <8dp) -> defers Click(1) by 130ms
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 200f, 200f))).isEmpty())
        val up1 = engine.onEvent(ev(GestureEventType.UP, 60, Triple(0, 202f, 201f)))
        assertEquals(listOf(DesktopGestureAction.FlushDeferredTap), up1)
        assertTrue(engine.hasPendingDeferredTap)

        // Tap-2 arrives within 130ms & <=24dp, then drags >=8dp -> ButtonDown(1) + MoveRelative, ZERO Click(1)!
        val down2 = engine.onEvent(ev(GestureEventType.DOWN, 140, Triple(0, 205f, 202f)))
        assertTrue("Tap-2 within 130ms must NOT flush Tap-1 yet", down2.isEmpty())

        // Even if the 130ms timer fires right before drag starts, it must NOT corrupt drag/double-click
        assertTrue(engine.onDeferredTapTimeout(195).isEmpty())

        // Crossing slop emits ONLY ButtonDown(1) (zero Click(1), zero MoveRelative jump on slop-exit)
        val dragStart = engine.onEvent(ev(GestureEventType.MOVE, 170, Triple(0, 225f, 202f)))
        assertEquals(listOf(DesktopGestureAction.ButtonDown(1)), dragStart)

        val dragMove = engine.onEvent(ev(GestureEventType.MOVE, 190, Triple(0, 250f, 202f)))
        assertTrue(dragMove.single() is DesktopGestureAction.MoveRelative)

        val dragUp = engine.onEvent(ev(GestureEventType.UP, 300, Triple(0, 280f, 202f)))
        assertEquals(listOf(DesktopGestureAction.ButtonUp(1)), dragUp)
    }

    @Test
    fun trackpadDoubleTapQuickReleaseEmitsDoubleClickAndFarTapFlushesImmediately() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD)

        // Double-click: Tap-1 UP @ 60, Tap-2 DOWN @ 150, 130ms timer @ 190, Tap-2 UP @ 210 -> 2x Click(1)
        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 300f, 300f)))
        assertEquals(listOf(DesktopGestureAction.FlushDeferredTap), engine.onEvent(ev(GestureEventType.UP, 60, Triple(0, 300f, 300f))))
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 150, Triple(0, 304f, 304f))).isEmpty())
        assertTrue(engine.onDeferredTapTimeout(190).isEmpty())
        val up2 = engine.onEvent(ev(GestureEventType.UP, 210, Triple(0, 304f, 304f)))
        assertEquals(listOf(DesktopGestureAction.Click(1), DesktopGestureAction.Click(1)), up2)

        // Single tap flushed on 130ms timeout
        engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 300f, 300f)))
        engine.onEvent(ev(GestureEventType.UP, 550, Triple(0, 300f, 300f)))
        assertEquals(listOf(DesktopGestureAction.Click(1)), engine.onDeferredTapTimeout(680))

        // Tap-2 landing >24dp away flushes Tap-1 immediately on DOWN and enters normal move
        engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 100f, 100f)))
        engine.onEvent(ev(GestureEventType.UP, 1050, Triple(0, 100f, 100f)))
        val farDown = engine.onEvent(ev(GestureEventType.DOWN, 1100, Triple(0, 200f, 100f)))
        assertEquals(listOf(DesktopGestureAction.Click(1)), farDown)
        assertTrue("Slop-exit re-anchor must emit nothing", engine.onEvent(ev(GestureEventType.MOVE, 1130, Triple(0, 230f, 100f))).isEmpty())
        val moveAfterFar = engine.onEvent(ev(GestureEventType.MOVE, 1146, Triple(0, 250f, 100f)))
        assertTrue(moveAfterFar.single() is DesktopGestureAction.MoveRelative)
    }

    @Test
    fun trackpadZeroLatencyTapAndLongPressRightClickWorkCleanly() {
        val zeroEngine = newEngine(mode = DesktopInputMode.TRACKPAD, zeroLatencyTap = true)
        zeroEngine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 50f, 50f)))
        assertEquals(listOf(DesktopGestureAction.Click(1)), zeroEngine.onEvent(ev(GestureEventType.UP, 60, Triple(0, 50f, 50f))))

        val engine = newEngine(mode = DesktopInputMode.TRACKPAD)
        engine.onEvent(ev(GestureEventType.DOWN, 100, Triple(0, 400f, 250f)))
        assertTrue(engine.hasPendingLongPress)
        assertTrue(engine.onLongPressTimeout(500).isEmpty()) // < 450ms
        val lp = engine.onLongPressTimeout(550)
        assertEquals(
            listOf(DesktopGestureAction.LongPressFeedback(400f, 250f), DesktopGestureAction.Click(3)),
            lp,
        )
        assertTrue("Release after long-press must not emit extra click", engine.onEvent(ev(GestureEventType.UP, 600, Triple(0, 400f, 250f))).isEmpty())
    }

    @Test
    fun trackpadSlowSlopCrossingNeverTriggersBallisticSpike() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 3.0f, sensitivity = 1.0f)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 100f))).isEmpty())

        var firstMove: DesktopGestureAction.MoveRelative? = null
        for (step in 1..15) {
            val actions = engine.onEvent(ev(GestureEventType.MOVE, step * 8L, Triple(0, 100f + step * 2f, 100f)))
            if (actions.isNotEmpty()) {
                assertEquals("Step 12 re-anchors with 0 movement; first MoveRelative is step 13", 13, step)
                firstMove = actions.single() as DesktopGestureAction.MoveRelative
                break
            }
        }
        val move = requireNotNull(firstMove) { "Expected MoveRelative immediately after slop-exit re-anchor" }
        assertTrue("Expected positive dx, got ${move.dx}", move.dx > 0f)
        assertTrue(
            "Slow post-slop move must stay at min gain without ballistic spike (got dx=${move.dx})",
            abs(move.dx) <= 2f * DesktopGestureEngine.ACCEL_MIN_GAIN + 0.1f,
        )
        assertEquals(0f, move.dy, 0.001f)
    }

    @Test
    fun trackpadDoubleTapDragCrossingSlopStartsSmoothlyWithoutJump() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 3.0f, sensitivity = 1.0f)

        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 200f, 200f))).isEmpty())
        assertEquals(
            listOf(DesktopGestureAction.FlushDeferredTap),
            engine.onEvent(ev(GestureEventType.UP, 50, Triple(0, 200f, 200f))),
        )
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 120, Triple(0, 200f, 200f))).isEmpty())

        var dragStart: List<DesktopGestureAction>? = null
        var dragStartStep = -1
        for (step in 1..15) {
            val actions = engine.onEvent(ev(GestureEventType.MOVE, 120L + step * 8L, Triple(0, 200f + step * 2f, 200f)))
            if (actions.isNotEmpty()) {
                assertEquals("Should cross 8dp (24px) slop at step 12", 12, step)
                dragStart = actions
                dragStartStep = step
                break
            }
        }
        val actions = requireNotNull(dragStart) { "Expected drag start actions upon crossing slop" }
        assertEquals(listOf(DesktopGestureAction.ButtonDown(1)), actions)

        val nextStep = dragStartStep + 1
        val nextMove = engine.onEvent(
            ev(GestureEventType.MOVE, 120L + nextStep * 8L, Triple(0, 200f + nextStep * 2f, 200f)),
        ).single() as DesktopGestureAction.MoveRelative
        assertTrue(
            "Expected smooth positive dx after slop-exit, got ${nextMove.dx}",
            nextMove.dx > 0f && abs(nextMove.dx) <= 2f * DesktopGestureEngine.ACCEL_MIN_GAIN + 0.1f,
        )
        assertEquals(0f, nextMove.dy, 0.001f)
    }

    @Test
    fun trackpadZeroDtJitterDoesNotSpikeToMaxGain() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 3.0f, sensitivity = 1.0f)

        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 100f)))
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 50, Triple(0, 130f, 100f))).isEmpty())

        val zeroDt = engine.onEvent(ev(GestureEventType.MOVE, 50, Triple(0, 133f, 100f)))
        val zeroMove = zeroDt.single() as DesktopGestureAction.MoveRelative
        assertTrue(
            "0ms jitter must stay well below MAX_GAIN (got dx=${zeroMove.dx})",
            zeroMove.dx > 0f && zeroMove.dx < 3f * 1.2f,
        )

        val oneMs = engine.onEvent(ev(GestureEventType.MOVE, 51, Triple(0, 136f, 100f)))
        val oneMove = oneMs.single() as DesktopGestureAction.MoveRelative
        assertTrue(
            "1ms jitter must stay well below MAX_GAIN (got dx=${oneMove.dx})",
            oneMove.dx > 0f && oneMove.dx < 3f * 1.2f,
        )
    }

    @Test
    fun trackpadPrimaryPointerReanchorProducesZeroJump() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 3.0f, sensitivity = 1.0f)

        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 100f)))
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 16, Triple(0, 130f, 100f))).isEmpty())
        val initial = engine.onEvent(ev(GestureEventType.MOVE, 24, Triple(0, 136f, 100f)))
        assertTrue(initial.single() is DesktopGestureAction.MoveRelative)

        val reanchor = engine.onEvent(ev(GestureEventType.MOVE, 32, Triple(2, 900f, 900f)))
        assertTrue("Re-anchoring to fallback pointer must emit zero jump, got $reanchor", reanchor.isEmpty())

        val next = engine.onEvent(ev(GestureEventType.MOVE, 48, Triple(2, 904f, 900f)))
        val move = next.single() as DesktopGestureAction.MoveRelative
        assertTrue("Expected small positive dx without jump, got dx=${move.dx}", move.dx > 0f && move.dx < 6f)
        assertEquals(0f, move.dy, 0.001f)
    }

    @Test
    fun trackpadSustainedFastFlickRampsAndReachesMaxGain() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD, density = 3.0f, sensitivity = 1.0f)

        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 100f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 8, Triple(0, 130f, 100f))).isEmpty())
        val frame1 = engine.onEvent(ev(GestureEventType.MOVE, 24, Triple(0, 220f, 100f)))
            .single() as DesktopGestureAction.MoveRelative
        assertTrue("Frame 1 should ramp smoothly above min gain, got ${frame1.dx}", frame1.dx > 90f * DesktopGestureEngine.ACCEL_MIN_GAIN)
        engine.onEvent(ev(GestureEventType.MOVE, 40, Triple(0, 310f, 100f)))
        val peak = engine.onEvent(ev(GestureEventType.MOVE, 56, Triple(0, 400f, 100f)))
            .single() as DesktopGestureAction.MoveRelative
        assertEquals(90f * DesktopGestureEngine.ACCEL_MAX_GAIN, peak.dx, 0.1f)
        assertEquals(0f, peak.dy, 0.001f)
    }

    /* ==================== Direct Touch Mode Tests (Default DESKTOP) ==================== */

    @Test
    fun directTouchDesktopProvidesZeroLatencyTapDoubleTripleTapSnapDragAndLongPress() {
        val engine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH)
        assertEquals(DesktopTouchPinchMode.DESKTOP, engine.config.touchPinchMode)

        // 1. Tap-1: DOWN emits nothing (so 2f/long-press never leaks left-click); UP emits immediate MoveAbsolute + Click(1)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 600f, 400f))).isEmpty())
        assertTrue(engine.hasPendingLongPress)
        assertFalse(engine.hasPendingTouchCoalesce)
        val up1 = engine.onEvent(ev(GestureEventType.UP, 40, Triple(0, 600f, 400f)))
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(600, 400), DesktopGestureAction.Click(1)), up1)

        // 2. Double-tap within 250ms & <=24dp with 15px finger jitter snaps to Tap-1 desktop pixel (600, 400)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 140, Triple(0, 615f, 400f))).isEmpty())
        val up2 = engine.onEvent(ev(GestureEventType.UP, 180, Triple(0, 615f, 400f)))
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(600, 400), DesktopGestureAction.Click(1)), up2)

        // 3. Triple-tap within 250ms & <=24dp with jitter still snaps to Tap-1 desktop pixel (600, 400)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 280, Triple(0, 608f, 410f))).isEmpty())
        val up3 = engine.onEvent(ev(GestureEventType.UP, 320, Triple(0, 608f, 410f)))
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(600, 400), DesktopGestureAction.Click(1)), up3)

        // After >250ms window expires, fresh tap lands at its own coordinates
        engine.onEvent(ev(GestureEventType.DOWN, 700, Triple(0, 615f, 400f)))
        assertEquals(
            listOf(DesktopGestureAction.MoveAbsolute(615, 400), DesktopGestureAction.Click(1)),
            engine.onEvent(ev(GestureEventType.UP, 740, Triple(0, 615f, 400f))),
        )

        // 4. 1-finger drag (>=12dp) -> MoveAbsolute(down) + ButtonDown(1) + MoveAbsolute(cur) -> MoveAbsolute -> ButtonUp(1)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 800f, 300f))).isEmpty())
        val dragStart = engine.onEvent(ev(GestureEventType.MOVE, 1020, Triple(0, 830f, 310f)))
        assertEquals(
            listOf(DesktopGestureAction.MoveAbsolute(800, 300), DesktopGestureAction.ButtonDown(1), DesktopGestureAction.MoveAbsolute(830, 310)),
            dragStart,
        )
        assertFalse(dragStart.any { it is DesktopGestureAction.TouchEvent })
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(900, 350)), engine.onEvent(ev(GestureEventType.MOVE, 1040, Triple(0, 900f, 350f))))
        assertEquals(listOf(DesktopGestureAction.ButtonUp(1)), engine.onEvent(ev(GestureEventType.UP, 1080, Triple(0, 900f, 350f))))

        // Interrupted drag releases ButtonUp(1) cleanly with zero leaked ButtonDown
        engine.onEvent(ev(GestureEventType.DOWN, 1200, Triple(0, 800f, 300f)))
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 1220, Triple(0, 840f, 300f))).contains(DesktopGestureAction.ButtonDown(1)))
        assertEquals(listOf(DesktopGestureAction.ButtonUp(1)), engine.onEvent(ev(GestureEventType.CANCEL, 1240, Triple(0, 840f, 300f))))

        // 5. 450ms stationary long-press -> LongPressFeedback + MoveAbsolute(down) + Click(3)
        engine.onEvent(ev(GestureEventType.DOWN, 2000, Triple(0, 500f, 200f)))
        assertTrue(engine.hasPendingLongPress)
        assertTrue(engine.onLongPressTimeout(2400).isEmpty())
        assertEquals(
            listOf(DesktopGestureAction.LongPressFeedback(500f, 200f), DesktopGestureAction.MoveAbsolute(500, 200), DesktopGestureAction.Click(3)),
            engine.onLongPressTimeout(2450),
        )
        assertTrue("Release after long-press must emit nothing", engine.onEvent(ev(GestureEventType.UP, 2550, Triple(0, 500f, 200f))).isEmpty())
    }

    /* ==================== Shared Multi-Finger & Peripheral Tests ==================== */

    @Test
    fun directTouchTwoFingerRightClickScrollPinchAndZoomedPanLeakZeroLeftClicks() {
        val engine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, naturalScroll = true)

        // 2-finger tap -> right click at midpoint with ZERO left-click
        val a1 = engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 400f, 400f)))
        val a2 = engine.onEvent(ev(GestureEventType.POINTER_DOWN, 20, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val a3 = engine.onEvent(ev(GestureEventType.POINTER_UP, 90, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val a4 = engine.onEvent(ev(GestureEventType.UP, 110, Triple(0, 400f, 400f)))
        val allTap = a1 + a2 + a3 + a4
        assertFalse(allTap.any { it is DesktopGestureAction.ButtonDown || it == DesktopGestureAction.Click(1) })
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(450, 400), DesktopGestureAction.Click(3)), allTap)

        // 2-finger smooth scroll at zoom 1.0x (naturalScroll=true: drag up -> dy1000 > 0; drag right -> dx1000 < 0)
        engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 400f, 400f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 510, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val scrollUp = engine.onEvent(ev(GestureEventType.MOVE, 540, Triple(0, 400f, 360f), Triple(1, 500f, 360f)))
            .filterIsInstance<DesktopGestureAction.SmoothScroll>()
        assertTrue("Expected positive SmoothScroll dy1000 on natural drag up, got $scrollUp", scrollUp.isNotEmpty() && scrollUp.last().dy1000 > 0)
        val scrollRight = engine.onEvent(ev(GestureEventType.MOVE, 570, Triple(0, 440f, 360f), Triple(1, 540f, 360f)))
            .filterIsInstance<DesktopGestureAction.SmoothScroll>()
        assertTrue("Expected negative SmoothScroll dx1000 on natural drag right, got $scrollRight", scrollRight.isNotEmpty() && scrollRight.last().dx1000 < 0)
        engine.onEvent(ev(GestureEventType.UP, 600, Triple(0, 440f, 360f)))

        // Classic scroll reverses direction (drag up -> dy1000 < 0)
        engine.config = engine.config.copy(naturalScroll = false)
        engine.onEvent(ev(GestureEventType.DOWN, 700, Triple(0, 400f, 400f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 710, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val classicUp = engine.onEvent(ev(GestureEventType.MOVE, 740, Triple(0, 400f, 360f), Triple(1, 500f, 360f)))
            .filterIsInstance<DesktopGestureAction.SmoothScroll>()
        assertTrue("Expected negative SmoothScroll dy1000 on classic drag up, got $classicUp", classicUp.isNotEmpty() && classicUp.last().dy1000 < 0)
        engine.onEvent(ev(GestureEventType.UP, 760, Triple(0, 400f, 360f)))

        // 2-finger pinch (|Δspan| > 18dp -> PinchZoom)
        engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 400f, 400f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1010, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val pinch = engine.onEvent(ev(GestureEventType.MOVE, 1040, Triple(0, 350f, 400f), Triple(1, 550f, 400f)))
        val pinchAction = pinch.single() as DesktopGestureAction.PinchZoom
        assertEquals(2.0f, pinchAction.scaleFactor, 0.01f)
        assertEquals(450f, pinchAction.focusX, 0.01f)
        assertEquals(400f, pinchAction.focusY, 0.01f)
        engine.onEvent(ev(GestureEventType.UP, 1060, Triple(0, 350f, 400f)))

        // 2-finger pan when zoomed (> 1.01x) -> ViewportPan instead of scroll
        engine.updateViewport(2000, 1000, 2000, 1000, DesktopViewportState(zoom = 2.0f))
        engine.onEvent(ev(GestureEventType.DOWN, 1200, Triple(0, 400f, 400f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1210, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
        val pan = engine.onEvent(ev(GestureEventType.MOVE, 1240, Triple(0, 430f, 420f), Triple(1, 530f, 420f)))
        assertEquals(listOf(DesktopGestureAction.ViewportPan(30f, 20f)), pan)
    }

    @Test
    fun threeFingerStationaryTapMiddleClicksWhileThreeFingerSwipeDownDoesNothing() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD)

        // Stationary 3-finger tap with staggered finger lift -> Click(2)
        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 300f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 20, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        engine.onEvent(ev(GestureEventType.POINTER_UP, 80, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        // Staggered move with 2 remaining pointers must NOT cancel 3-finger tap
        engine.onEvent(ev(GestureEventType.MOVE, 85, Triple(0, 301f, 300f), Triple(1, 401f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_UP, 90, Triple(0, 301f, 300f), Triple(1, 401f, 300f), actionIndex = 1))
        val tap3 = engine.onEvent(ev(GestureEventType.UP, 100, Triple(0, 301f, 300f)))
        assertEquals(listOf(DesktopGestureAction.Click(2)), tap3)

        // 3-finger swipe-down (OEM screenshot gesture) -> MUST emit ZERO actions!
        val swipeActions = mutableListOf<DesktopGestureAction>()
        swipeActions += engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 300f, 300f)))
        swipeActions += engine.onEvent(ev(GestureEventType.POINTER_DOWN, 510, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        swipeActions += engine.onEvent(ev(GestureEventType.POINTER_DOWN, 520, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        swipeActions += engine.onEvent(ev(GestureEventType.MOVE, 560, Triple(0, 300f, 400f), Triple(1, 400f, 400f), Triple(2, 500f, 400f)))
        swipeActions += engine.onEvent(ev(GestureEventType.UP, 600, Triple(0, 300f, 400f)))
        assertTrue("3-finger swipe-down must never trigger any action, got $swipeActions", swipeActions.isEmpty())

        // Disabled three-finger tap emits nothing
        engine.config = engine.config.copy(threeFingerTapAction = ThreeFingerTapAction.DISABLED)
        engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 300f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1010, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1020, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 1090, Triple(0, 300f, 300f))).isEmpty())
    }

    @Test
    fun hardwareMouseFiveButtonsHoverAndStylusPassthroughMapAccurately() {
        val vp = DesktopViewportState(zoom = 1.0f)

        // Hover move
        val hover = DesktopGestureEngine.mapPeripheralPointerEvent(
            PeripheralPointerEvent(PeripheralEventType.HOVER_MOVE, 640f, 360f),
            1280, 720, 1280, 720, vp,
        )
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(640, 360)), hover)

        // 5 hardware mouse buttons: Primary(1), Secondary(3), Tertiary(2), Back(8), Forward(9)
        val buttonCases = listOf(
            MotionEvent.BUTTON_PRIMARY to 1,
            MotionEvent.BUTTON_SECONDARY to 3,
            MotionEvent.BUTTON_TERTIARY to 2,
            MotionEvent.BUTTON_BACK to 8,
            MotionEvent.BUTTON_FORWARD to 9,
        )
        for ((androidBtn, x11Btn) in buttonCases) {
            val press = DesktopGestureEngine.mapPeripheralPointerEvent(
                PeripheralPointerEvent(PeripheralEventType.BUTTON_PRESS, 100f, 200f, actionButton = androidBtn),
                1280, 720, 1280, 720, vp,
            )
            assertEquals(listOf(DesktopGestureAction.MoveAbsolute(100, 200), DesktopGestureAction.ButtonDown(x11Btn)), press)

            val release = DesktopGestureEngine.mapPeripheralPointerEvent(
                PeripheralPointerEvent(PeripheralEventType.BUTTON_RELEASE, 100f, 200f, actionButton = androidBtn),
                1280, 720, 1280, 720, vp,
            )
            assertEquals(listOf(DesktopGestureAction.MoveAbsolute(100, 200), DesktopGestureAction.ButtonUp(x11Btn)), release)
        }

        // Scroll wheel vertical & horizontal
        val scroll = DesktopGestureEngine.mapPeripheralPointerEvent(
            PeripheralPointerEvent(PeripheralEventType.SCROLL, 100f, 200f, vScroll = -2f, hScroll = 1f),
            1280, 720, 1280, 720, vp,
        )
        assertEquals(
            listOf(DesktopGestureAction.Scroll(5), DesktopGestureAction.Scroll(5), DesktopGestureAction.Scroll(7)),
            scroll,
        )

        // Stylus contact with barrel button -> native XI2 StylusEvent with IN_RANGE | TIP | BTN1
        val stylusDown = DesktopGestureEngine.mapPeripheralPointerEvent(
            PeripheralPointerEvent(PeripheralEventType.DOWN, 320f, 180f, buttonState = MotionEvent.BUTTON_STYLUS_PRIMARY, isStylus = true),
            1280, 720, 1280, 720, vp,
        )
        assertEquals(
            listOf(
                DesktopGestureAction.StylusEvent(
                    flags = DesktopStylusFlags.IN_RANGE or DesktopStylusFlags.TIP or DesktopStylusFlags.BTN1,
                    pressure = 32768, tiltX = 0, tiltY = 0, rotation = 0, xFp16 = 320 * 65536, yFp16 = 180 * 65536,
                ),
            ),
            stylusDown,
        )
    }

    /* ==================== Letterboxed Dark Margin Tests (Shape A) ==================== */

    private fun newLetterboxedEngine(
        mode: DesktopInputMode,
        density: Float = 2.0f,
        zoom: Float = 1.0f,
    ): DesktopGestureEngine = DesktopGestureEngine(
        density = density,
        config = DesktopGestureConfig(mode = mode, naturalScroll = true),
    ).apply {
        // 1984x892 desktop centered in 1050x1850 portrait view: desktop Y in [688.96 .. 1161.04],
        // 12dp halo at density=2.0 -> 24px -> accepted Y in [664.96 .. 1185.04].
        updateViewport(1984, 892, 1050, 1850, DesktopViewportState(zoom = zoom))
    }

    @Test
    fun directTouchIgnoresTapDragLongPressAndMultiTapInDarkLetterboxMargin() {
        val engine = newLetterboxedEngine(DesktopInputMode.DIRECT_TOUCH)

        // 1. Single tap in bottom dark margin -> zero actions
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 500f, 1500f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 60, Triple(0, 502f, 1501f))).isEmpty())

        // 2. Single-finger drag starting in dark margin into desktop -> never starts DIRECT_DRAGGING
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 200, Triple(0, 500f, 1500f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 240, Triple(0, 500f, 900f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 280, Triple(0, 500f, 900f))).isEmpty())

        // 3. Long-press in top dark margin -> zero feedback, zero right-click
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 500f, 200f))).isEmpty())
        assertFalse(engine.hasPendingLongPress)
        assertTrue(engine.onLongPressTimeout(1000).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 1050, Triple(0, 500f, 200f))).isEmpty())

        // 4. 2-finger right-click tap in bottom dark margin -> zero actions
        engine.onEvent(ev(GestureEventType.DOWN, 1200, Triple(0, 400f, 1500f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1210, Triple(0, 400f, 1500f), Triple(1, 600f, 1500f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_UP, 1260, Triple(0, 400f, 1500f), Triple(1, 600f, 1500f), actionIndex = 1))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 1280, Triple(0, 400f, 1500f))).isEmpty())

        // 5. 3-finger middle-click tap in bottom dark margin -> zero actions
        engine.onEvent(ev(GestureEventType.DOWN, 1500, Triple(0, 350f, 1500f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1510, Triple(0, 350f, 1500f), Triple(1, 500f, 1500f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1520, Triple(0, 350f, 1500f), Triple(1, 500f, 1500f), Triple(2, 650f, 1500f), actionIndex = 2))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 1580, Triple(0, 350f, 1500f))).isEmpty())
    }

    @Test
    fun directTouchAccepts12dpEdgeHaloAndAllowsOngoingDragPastEdges() {
        val engine = newLetterboxedEngine(DesktopInputMode.DIRECT_TOUCH, density = 2.0f)

        // Tap 16.96px above top desktop edge (within 12dp = 24px halo) -> accepted & clamped to y=0
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 525f, 672f))).isEmpty())
        assertTrue(engine.hasPendingLongPress)
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(992, 0), DesktopGestureAction.Click(1)), engine.onEvent(ev(GestureEventType.UP, 30, Triple(0, 525f, 672f))))

        // Tap 16.96px below bottom desktop edge (within 24px halo) -> accepted & clamped to y=891
        engine.onEvent(ev(GestureEventType.DOWN, 400, Triple(0, 525f, 1178f)))
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(992, 891), DesktopGestureAction.Click(1)), engine.onEvent(ev(GestureEventType.UP, 430, Triple(0, 525f, 1178f))))

        // Drag started inside desktop continues freely when finger moves past bottom edge into margin
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 525f, 925f))).isEmpty())
        val dragStart = engine.onEvent(ev(GestureEventType.MOVE, 1020, Triple(0, 525f, 980f)))
        assertEquals(3, dragStart.size)
        assertTrue(dragStart[0] is DesktopGestureAction.MoveAbsolute && dragStart[2] is DesktopGestureAction.MoveAbsolute)
        assertEquals(DesktopGestureAction.ButtonDown(1), dragStart[1])
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(992, 891)), engine.onEvent(ev(GestureEventType.MOVE, 1060, Triple(0, 525f, 1400f))))
        assertEquals(listOf(DesktopGestureAction.ButtonUp(1)), engine.onEvent(ev(GestureEventType.UP, 1100, Triple(0, 525f, 1400f))))
    }

    @Test
    fun directTouchTwoFingerPinchScrollAndPanStillWorkFromDarkMargin() {
        val engine = newLetterboxedEngine(DesktopInputMode.DIRECT_TOUCH, density = 2.0f)

        // 2-finger pinch starting in bottom dark margin -> emits PinchZoom
        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 400f, 1500f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 400f, 1500f), Triple(1, 600f, 1500f), actionIndex = 1))
        val pinch = engine.onEvent(ev(GestureEventType.MOVE, 40, Triple(0, 300f, 1500f), Triple(1, 700f, 1500f)))
        val pinchAction = pinch.single() as DesktopGestureAction.PinchZoom
        assertEquals(2.0f, pinchAction.scaleFactor, 0.01f)
        engine.onEvent(ev(GestureEventType.UP, 70, Triple(0, 300f, 1500f)))

        // 2-finger smooth scroll starting in bottom dark margin -> emits SmoothScroll(dy1000 > 0)
        engine.onEvent(ev(GestureEventType.DOWN, 300, Triple(0, 400f, 1500f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 310, Triple(0, 400f, 1500f), Triple(1, 600f, 1500f), actionIndex = 1))
        val scroll = engine.onEvent(ev(GestureEventType.MOVE, 350, Triple(0, 400f, 1420f), Triple(1, 600f, 1420f)))
            .filterIsInstance<DesktopGestureAction.SmoothScroll>()
        assertTrue("Expected positive SmoothScroll dy1000 from dark margin, got $scroll", scroll.isNotEmpty() && scroll.last().dy1000 > 0)
        engine.onEvent(ev(GestureEventType.UP, 380, Triple(0, 400f, 1420f)))

        // 2-finger pan when zoomed (2.0x) from bottom dark margin -> emits ViewportPan
        engine.updateViewport(1984, 892, 1050, 1850, DesktopViewportState(zoom = 2.0f))
        engine.onEvent(ev(GestureEventType.DOWN, 600, Triple(0, 400f, 1750f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 610, Triple(0, 400f, 1750f), Triple(1, 600f, 1750f), actionIndex = 1))
        val pan = engine.onEvent(ev(GestureEventType.MOVE, 640, Triple(0, 450f, 1750f), Triple(1, 650f, 1750f)))
        assertEquals(listOf(DesktopGestureAction.ViewportPan(50f, 0f)), pan)
    }

    @Test
    fun trackpadWorksFullWidthAndHeightInsideDarkBottomMargin() {
        val engine = newLetterboxedEngine(DesktopInputMode.TRACKPAD, density = 2.0f)

        // Relative pointer movement in dark bottom margin (y=1550)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 400f, 1550f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 20, Triple(0, 460f, 1550f))).isEmpty())
        val move = engine.onEvent(ev(GestureEventType.MOVE, 36, Triple(0, 500f, 1550f)))
        val rel = move.single() as DesktopGestureAction.MoveRelative
        assertTrue("Expected positive relative dx from dark margin, got ${rel.dx}", rel.dx > 0f)
        engine.onEvent(ev(GestureEventType.UP, 50, Triple(0, 500f, 1550f)))

        // Tap + deferred click in dark bottom margin
        engine.onEvent(ev(GestureEventType.DOWN, 200, Triple(0, 500f, 1600f)))
        assertEquals(
            listOf(DesktopGestureAction.FlushDeferredTap),
            engine.onEvent(ev(GestureEventType.UP, 250, Triple(0, 500f, 1600f))),
        )
        assertEquals(listOf(DesktopGestureAction.Click(1)), engine.onDeferredTapTimeout(390))

        // Long-press right-click in dark bottom margin
        engine.onEvent(ev(GestureEventType.DOWN, 600, Triple(0, 500f, 1600f)))
        assertTrue(engine.hasPendingLongPress)
        assertEquals(
            listOf(DesktopGestureAction.LongPressFeedback(500f, 1600f), DesktopGestureAction.Click(3)),
            engine.onLongPressTimeout(1060),
        )
        engine.onEvent(ev(GestureEventType.UP, 1100, Triple(0, 500f, 1600f)))

        // 2-finger right-click tap in dark bottom margin
        engine.onEvent(ev(GestureEventType.DOWN, 1300, Triple(0, 400f, 1600f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1310, Triple(0, 400f, 1600f), Triple(1, 600f, 1600f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_UP, 1350, Triple(0, 400f, 1600f), Triple(1, 600f, 1600f), actionIndex = 1))
        assertEquals(
            listOf(DesktopGestureAction.Click(3)),
            engine.onEvent(ev(GestureEventType.UP, 1370, Triple(0, 400f, 1600f))),
        )
    }

    /* ==================== 4-Finger & 3-Finger HUD Summon Tests ==================== */

    @Test
    fun fourFingerStationaryTapAlwaysSummonsHudInBothModesAndDarkMargin() {
        val cases = listOf(
            newEngine(mode = DesktopInputMode.TRACKPAD, threeFinger = ThreeFingerTapAction.DISABLED),
            newEngine(mode = DesktopInputMode.DIRECT_TOUCH, threeFinger = ThreeFingerTapAction.MIDDLE_CLICK),
            newLetterboxedEngine(DesktopInputMode.DIRECT_TOUCH, density = 2.0f).apply {
                config = config.copy(threeFingerTapAction = ThreeFingerTapAction.DISABLED)
            },
        )
        for (engine in cases) {
            // Land 4 fingers in bottom dark margin (y=1550 for letterboxed) with staggered lift
            assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 200f, 1550f))).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 200f, 1550f), Triple(1, 350f, 1550f), actionIndex = 1)).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 20, Triple(0, 200f, 1550f), Triple(1, 350f, 1550f), Triple(2, 500f, 1550f), actionIndex = 2)).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 30, Triple(0, 200f, 1550f), Triple(1, 350f, 1550f), Triple(2, 500f, 1550f), Triple(3, 650f, 1550f), actionIndex = 3)).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_UP, 90, Triple(0, 200f, 1550f), Triple(1, 350f, 1550f), Triple(2, 500f, 1550f), Triple(3, 650f, 1550f), actionIndex = 3)).isEmpty())
            // Small jitter during staggered lift must NOT cancel 4-finger summon
            assertTrue(engine.onEvent(ev(GestureEventType.MOVE, 95, Triple(0, 202f, 1551f), Triple(1, 352f, 1550f), Triple(2, 499f, 1551f))).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_UP, 105, Triple(0, 202f, 1551f), Triple(1, 352f, 1550f), Triple(2, 499f, 1551f), actionIndex = 2)).isEmpty())
            assertTrue(engine.onEvent(ev(GestureEventType.POINTER_UP, 115, Triple(0, 202f, 1551f), Triple(1, 352f, 1550f), actionIndex = 1)).isEmpty())
            val up = engine.onEvent(ev(GestureEventType.UP, 125, Triple(0, 202f, 1551f)))
            assertEquals(listOf(DesktopGestureAction.SummonHud), up)
        }
    }

    @Test
    fun fourFingerDragTimeoutOrFifthFingerCancelsSummonCleanly() {
        val engine = newEngine(mode = DesktopInputMode.TRACKPAD)

        // 1. Any single finger dragging > 20dp cancels 4-finger summon
        engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 100f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 100f, 300f), Triple(1, 200f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 20, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), actionIndex = 2))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 30, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), Triple(3, 400f, 300f), actionIndex = 3))
        engine.onEvent(ev(GestureEventType.MOVE, 60, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), Triple(3, 450f, 300f)))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 90, Triple(0, 100f, 300f))).isEmpty())

        // 2. Holding > MULTI_TAP_MAX_DURATION_MS cancels 4-finger summon
        engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 100f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 510, Triple(0, 100f, 300f), Triple(1, 200f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 520, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), actionIndex = 2))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 530, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), Triple(3, 400f, 300f), actionIndex = 3))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 850, Triple(0, 100f, 300f))).isEmpty())

        // 3. Fifth finger joining cancels 4-finger summon
        engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 100f, 300f)))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1010, Triple(0, 100f, 300f), Triple(1, 200f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1020, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), actionIndex = 2))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1030, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), Triple(3, 400f, 300f), actionIndex = 3))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1040, Triple(0, 100f, 300f), Triple(1, 200f, 300f), Triple(2, 300f, 300f), Triple(3, 400f, 300f), Triple(4, 500f, 300f), actionIndex = 4))
        assertTrue(engine.onEvent(ev(GestureEventType.UP, 1080, Triple(0, 100f, 300f))).isEmpty())
    }

    @Test
    fun threeFingerOpenHudEmitsSummonHudEvenInDarkMarginWhilePreservingMiddleClick() {
        // 1. Trackpad + OPEN_HUD -> SummonHud
        val trackpad = newEngine(mode = DesktopInputMode.TRACKPAD, threeFinger = ThreeFingerTapAction.OPEN_HUD)
        trackpad.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 300f, 300f)))
        trackpad.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        trackpad.onEvent(ev(GestureEventType.POINTER_DOWN, 20, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        assertEquals(
            listOf(DesktopGestureAction.SummonHud),
            trackpad.onEvent(ev(GestureEventType.UP, 90, Triple(0, 300f, 300f))),
        )

        // 2. Direct Touch + OPEN_HUD in bottom dark margin -> STILL emits SummonHud!
        val directLetterboxed = newLetterboxedEngine(DesktopInputMode.DIRECT_TOUCH, density = 2.0f).apply {
            config = config.copy(threeFingerTapAction = ThreeFingerTapAction.OPEN_HUD)
        }
        directLetterboxed.onEvent(ev(GestureEventType.DOWN, 200, Triple(0, 350f, 1550f)))
        directLetterboxed.onEvent(ev(GestureEventType.POINTER_DOWN, 210, Triple(0, 350f, 1550f), Triple(1, 500f, 1550f), actionIndex = 1))
        directLetterboxed.onEvent(ev(GestureEventType.POINTER_DOWN, 220, Triple(0, 350f, 1550f), Triple(1, 500f, 1550f), Triple(2, 650f, 1550f), actionIndex = 2))
        assertEquals(
            listOf(DesktopGestureAction.SummonHud),
            directLetterboxed.onEvent(ev(GestureEventType.UP, 280, Triple(0, 350f, 1550f))),
        )

        // 3. Direct Touch + MIDDLE_CLICK inside desktop -> MoveAbsolute + Click(2)
        val directInside = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, threeFinger = ThreeFingerTapAction.MIDDLE_CLICK)
        directInside.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 300f, 300f)))
        directInside.onEvent(ev(GestureEventType.POINTER_DOWN, 510, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        directInside.onEvent(ev(GestureEventType.POINTER_DOWN, 520, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        assertEquals(
            listOf(DesktopGestureAction.MoveAbsolute(400, 300), DesktopGestureAction.Click(2)),
            directInside.onEvent(ev(GestureEventType.UP, 580, Triple(0, 300f, 300f))),
        )
    }
}
