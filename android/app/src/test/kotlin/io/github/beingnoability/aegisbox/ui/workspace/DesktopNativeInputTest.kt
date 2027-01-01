package io.github.beingnoability.aegisbox.ui.workspace

import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.settings.InputSettingsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class DesktopNativeInputTest {

    @get:Rule
    val rule = createComposeRule()

    private fun ev(
        type: GestureEventType,
        t: Long,
        vararg pts: Triple<Int, Float, Float>,
        actionIndex: Int = 0,
    ): GestureEvent = GestureEvent(
        type = type,
        eventTimeMs = t,
        pointers = pts.map { GesturePointer(it.first, it.second, it.third) },
        actionIndex = actionIndex,
    )

    private fun newEngine(
        mode: DesktopInputMode = DesktopInputMode.DIRECT_TOUCH,
        density: Float = 1.0f,
        naturalScroll: Boolean = true,
        threeFinger: ThreeFingerTapAction = ThreeFingerTapAction.MIDDLE_CLICK,
        touchPinchMode: DesktopTouchPinchMode = DesktopTouchPinchMode.DESKTOP,
        zoom: Float = 1.0f,
    ): DesktopGestureEngine = DesktopGestureEngine(
        density = density,
        config = DesktopGestureConfig(
            mode = mode,
            sensitivity = 1.0f,
            naturalScroll = naturalScroll,
            trackpadZeroLatencyTap = false,
            threeFingerTapAction = threeFinger,
            touchPinchMode = touchPinchMode,
        ),
    ).apply {
        updateViewport(2000, 1000, 2000, 1000, DesktopViewportState(zoom = zoom))
    }

    private fun obtainStylusEvent(
        action: Int,
        x: Float,
        y: Float,
        toolType: Int = MotionEvent.TOOL_TYPE_STYLUS,
        pressure: Float = 0f,
        tiltRad: Float = 0f,
        orientationRad: Float = 0f,
        buttonState: Int = 0,
    ): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; this.toolType = toolType })
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x; this.y = y; this.pressure = pressure; this.orientation = orientationRad
                setAxisValue(MotionEvent.AXIS_TILT, tiltRad)
            },
        )
        return MotionEvent.obtain(0L, 100L, action, 1, props, coords, 0, buttonState, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0)
    }

    private fun assertCoordFp16Approx(expectedPx: Int, actualFp16: Int) {
        val expectedFp16 = expectedPx shl 16
        assertTrue(
            "Expected fp16 near $expectedFp16 (${expectedPx}px), got $actualFp16",
            abs(actualFp16 - expectedFp16) <= 1024,
        )
    }

    private fun setNarrowContent(content: @Composable () -> Unit) {
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(modifier = Modifier.fillMaxSize().testTag("narrow_viewport")) { content() }
                }
            }
        }
    }

    private fun assertWithinViewportWidth(tag: String, rootBounds: DpRect) {
        val bounds = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("$tag left ${bounds.left} clipped past ${rootBounds.left}", bounds.left >= rootBounds.left - 1.dp)
        assertTrue("$tag right ${bounds.right} clipped past ${rootBounds.right}", bounds.right <= rootBounds.right + 1.dp)
    }

    private fun assertSingleLineNotEllipsized(labelTag: String) {
        val node = rule.onNodeWithTag(labelTag, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val ok = node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for $labelTag", ok && layouts.isNotEmpty())
        val layout = layouts.first()
        assertEquals("$labelTag must stay single-line at 360dp / 1.3x", 1, layout.lineCount)
        assertFalse("$labelTag must not ellipsize at 360dp / 1.3x", layout.isLineEllipsized(0))
    }

    /* ==================== 1. DesktopTouchPinchMode.fromId & Defaults ==================== */

    @Test
    fun touchPinchModeFromIdMapsLegacyIdsToDesktopAndHonorsMultitouchOptIn() {
        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.fromId("desktop"))
        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.fromId("auto"))
        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.fromId("magnify"))
        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.fromId(null))
        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.fromId("unknown"))
        assertEquals(DesktopTouchPinchMode.MULTITOUCH, DesktopTouchPinchMode.fromId("multitouch"))

        assertEquals(DesktopTouchPinchMode.DESKTOP, DesktopGestureConfig().touchPinchMode)
        assertEquals(DesktopTouchPinchMode.DESKTOP.id, AegisUiState().desktopTouchPinchMode)
    }

    /* ==================== 2. Direct Touch MULTITOUCH 1f Coalesce & Native Hold ==================== */

    @Test
    fun directTouchMultitouchSingleFingerTapScrollAndHoldEmitNativeTouchWithoutHostLongPress() {
        val engine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, touchPinchMode = DesktopTouchPinchMode.MULTITOUCH)

        // 2a. Quick 1f tap (<35ms): buffered on DOWN, instant BEGIN + END on UP
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 600f, 400f))).isEmpty())
        assertTrue(engine.hasPendingTouchCoalesce)
        assertFalse("MULTITOUCH mode must not schedule host long-press", engine.hasPendingLongPress)

        val tapUp = engine.onEvent(ev(GestureEventType.UP, 20, Triple(0, 601f, 400f)))
        assertFalse(engine.hasPendingTouchCoalesce)
        assertEquals(2, tapUp.size)
        val tapBegin = tapUp[0] as DesktopGestureAction.TouchEvent
        val tapEnd = tapUp[1] as DesktopGestureAction.TouchEvent
        assertEquals(0, tapBegin.touchId)
        assertEquals(DesktopTouchPhase.BEGIN, tapBegin.phase)
        assertCoordFp16Approx(600, tapBegin.xFp16)
        assertCoordFp16Approx(400, tapBegin.yFp16)
        assertEquals(DesktopTouchPhase.END, tapEnd.phase)

        // 2b. 1f scroll/drag (>=6dp within <35ms): instant BEGIN + UPDATE with 0ms lag
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 100, Triple(0, 600f, 400f))).isEmpty())
        val dragStart = engine.onEvent(ev(GestureEventType.MOVE, 104, Triple(0, 600f, 412f)))
        assertFalse(engine.hasPendingTouchCoalesce)
        assertEquals(2, dragStart.size)
        val dragBegin = dragStart[0] as DesktopGestureAction.TouchEvent
        val dragUpdate = dragStart[1] as DesktopGestureAction.TouchEvent
        assertEquals(DesktopTouchPhase.BEGIN, dragBegin.phase)
        assertEquals(DesktopTouchPhase.UPDATE, dragUpdate.phase)
        assertCoordFp16Approx(400, dragBegin.yFp16)
        assertCoordFp16Approx(412, dragUpdate.yFp16)

        val dragCont = engine.onEvent(ev(GestureEventType.MOVE, 120, Triple(0, 600f, 460f)))
        assertEquals(DesktopTouchPhase.UPDATE, (dragCont.single() as DesktopGestureAction.TouchEvent).phase)
        val dragEnd = engine.onEvent(ev(GestureEventType.UP, 140, Triple(0, 600f, 460f)))
        assertEquals(DesktopTouchPhase.END, (dragEnd.single() as DesktopGestureAction.TouchEvent).phase)

        // 2c. 1f hold: 35ms timeout flushes BEGIN; 450ms emits ZERO host Click(3)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 700f, 300f))).isEmpty())
        assertTrue(engine.onTouchCoalesceTimeout(520).isEmpty())
        assertTrue(engine.hasPendingTouchCoalesce)

        val holdBegin = engine.onTouchCoalesceTimeout(540).single() as DesktopGestureAction.TouchEvent
        assertFalse(engine.hasPendingTouchCoalesce)
        assertEquals(DesktopTouchPhase.BEGIN, holdBegin.phase)
        assertCoordFp16Approx(700, holdBegin.xFp16)
        assertCoordFp16Approx(300, holdBegin.yFp16)

        assertTrue("MULTITOUCH hold must emit zero host Click(3)", engine.onLongPressTimeout(1000).isEmpty())
        val holdEnd = engine.onEvent(ev(GestureEventType.UP, 1050, Triple(0, 700f, 300f)))
        assertEquals(DesktopTouchPhase.END, (holdEnd.single() as DesktopGestureAction.TouchEvent).phase)
    }

    /* ==================== 3. Direct Touch MULTITOUCH Multi-Finger Arbitration ==================== */

    @Test
    fun directTouchMultitouchSupportsRightClickNativePinchLateFingersSwipeGuardAndFourFingerCancel() {
        val engine = newEngine(
            mode = DesktopInputMode.DIRECT_TOUCH,
            touchPinchMode = DesktopTouchPinchMode.MULTITOUCH,
            threeFinger = ThreeFingerTapAction.MIDDLE_CLICK,
        )

        // 3a. 2f stationary tap (<160ms, <8dp, <10dp span) -> MoveAbsolute + Click(3) with zero TouchEvent
        val tap2 = buildList {
            addAll(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 400f, 400f))))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 12, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 70, Triple(0, 401f, 400f), Triple(1, 501f, 401f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.UP, 85, Triple(0, 401f, 400f))))
        }
        assertFalse(tap2.any { it is DesktopGestureAction.TouchEvent })
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(450, 400), DesktopGestureAction.Click(3)), tap2)

        // 3b. 2f pinch (>=10dp span) -> flushes TouchEvent(0, BEGIN) + TouchEvent(1, BEGIN) natively (zero PinchZoom)
        assertTrue(engine.onEvent(ev(GestureEventType.DOWN, 300, Triple(0, 400f, 400f))).isEmpty())
        assertTrue(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 312, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1)).isEmpty())
        val pinchStart = engine.onEvent(ev(GestureEventType.MOVE, 330, Triple(0, 380f, 400f), Triple(1, 520f, 400f)))
        assertFalse(pinchStart.any { it is DesktopGestureAction.PinchZoom })
        val beginIds = pinchStart.filterIsInstance<DesktopGestureAction.TouchEvent>()
            .filter { it.phase == DesktopTouchPhase.BEGIN }.map { it.touchId }.toSet()
        assertEquals(setOf(0, 1), beginIds)

        val pinchMove = engine.onEvent(ev(GestureEventType.MOVE, 346, Triple(0, 360f, 400f), Triple(1, 540f, 400f)))
        assertTrue(pinchMove.filterIsInstance<DesktopGestureAction.TouchEvent>().any { it.phase == DesktopTouchPhase.UPDATE })
        val up1 = engine.onEvent(ev(GestureEventType.POINTER_UP, 370, Triple(0, 360f, 400f), Triple(1, 540f, 400f), actionIndex = 1))
        assertTrue(up1.filterIsInstance<DesktopGestureAction.TouchEvent>().any { it.touchId == 1 && it.phase == DesktopTouchPhase.END })
        val up0 = engine.onEvent(ev(GestureEventType.UP, 390, Triple(0, 360f, 400f)))
        assertTrue(up0.filterIsInstance<DesktopGestureAction.TouchEvent>().any { it.touchId == 0 && it.phase == DesktopTouchPhase.END })

        // 3c. Late 2nd finger (after finger 0 live) -> instant TouchEvent(1, BEGIN)
        engine.onEvent(ev(GestureEventType.DOWN, 600, Triple(0, 400f, 400f)))
        assertEquals(DesktopTouchPhase.BEGIN, (engine.onTouchCoalesceTimeout(640).single() as DesktopGestureAction.TouchEvent).phase)
        val late2 = engine.onEvent(ev(GestureEventType.POINTER_DOWN, 700, Triple(0, 400f, 400f), Triple(1, 550f, 420f), actionIndex = 1))
        assertFalse(late2.any { it is DesktopGestureAction.TouchCancelAll })
        val late2Ev = late2.filterIsInstance<DesktopGestureAction.TouchEvent>().single()
        assertEquals(1, late2Ev.touchId)
        assertEquals(DesktopTouchPhase.BEGIN, late2Ev.phase)
        engine.onEvent(ev(GestureEventType.POINTER_UP, 740, Triple(0, 400f, 400f), Triple(1, 550f, 420f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.UP, 760, Triple(0, 400f, 400f)))

        // 3d. 3f tap during coalesce -> ThreeFingerTapAction; 3f OEM swipe -> ignored
        val tap3 = buildList {
            addAll(engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 300f, 300f))))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1008, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1016, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1060, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1070, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.UP, 1080, Triple(0, 300f, 300f))))
        }
        assertFalse(tap3.any { it is DesktopGestureAction.TouchEvent })
        assertEquals(listOf(DesktopGestureAction.MoveAbsolute(400, 300), DesktopGestureAction.Click(2)), tap3)

        val swipe3 = buildList {
            addAll(engine.onEvent(ev(GestureEventType.DOWN, 1200, Triple(0, 300f, 300f))))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1210, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1220, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.MOVE, 1260, Triple(0, 300f, 420f), Triple(1, 400f, 420f), Triple(2, 500f, 420f))))
            addAll(engine.onEvent(ev(GestureEventType.UP, 1300, Triple(0, 300f, 420f))))
        }
        assertTrue("3f OEM swipe must emit zero actions, got $swipe3", swipe3.isEmpty())

        // 3e. 3f during active multi-touch -> native 3rd finger TouchEvent(2, BEGIN)
        engine.onEvent(ev(GestureEventType.DOWN, 1500, Triple(0, 300f, 300f)))
        engine.onTouchCoalesceTimeout(1540)
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1560, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        val active3 = engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1580, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        val thirdBegin = active3.filterIsInstance<DesktopGestureAction.TouchEvent>().single()
        assertEquals(2, thirdBegin.touchId)
        assertEquals(DesktopTouchPhase.BEGIN, thirdBegin.phase)
        engine.onEvent(ev(GestureEventType.POINTER_UP, 1610, Triple(0, 300f, 300f), Triple(1, 400f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        engine.onEvent(ev(GestureEventType.POINTER_UP, 1620, Triple(0, 300f, 300f), Triple(1, 400f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.UP, 1630, Triple(0, 300f, 300f)))

        // 3f. 4f tap from coalesce -> SummonHud + zero TouchEvent; from active multi-touch -> TouchCancelAll + SummonHud
        val hud4 = buildList {
            addAll(engine.onEvent(ev(GestureEventType.DOWN, 1800, Triple(0, 200f, 300f))))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1808, Triple(0, 200f, 300f), Triple(1, 350f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1816, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1824, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), Triple(3, 650f, 300f), actionIndex = 3)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1870, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), Triple(3, 650f, 300f), actionIndex = 3)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1880, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1890, Triple(0, 200f, 300f), Triple(1, 350f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.UP, 1900, Triple(0, 200f, 300f))))
        }
        assertFalse(hud4.any { it is DesktopGestureAction.TouchEvent })
        assertEquals(listOf(DesktopGestureAction.SummonHud), hud4)

        engine.onEvent(ev(GestureEventType.DOWN, 2000, Triple(0, 200f, 300f)))
        engine.onTouchCoalesceTimeout(2040)
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 2050, Triple(0, 200f, 300f), Triple(1, 350f, 300f), actionIndex = 1))
        engine.onEvent(ev(GestureEventType.POINTER_DOWN, 2060, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), actionIndex = 2))
        val all4f = buildList {
            addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 2070, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), Triple(3, 650f, 300f), actionIndex = 3)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 2110, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), Triple(3, 650f, 300f), actionIndex = 3)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 2120, Triple(0, 200f, 300f), Triple(1, 350f, 300f), Triple(2, 500f, 300f), actionIndex = 2)))
            addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 2130, Triple(0, 200f, 300f), Triple(1, 350f, 300f), actionIndex = 1)))
            addAll(engine.onEvent(ev(GestureEventType.UP, 2140, Triple(0, 200f, 300f))))
        }
        val cancelIdx = all4f.indexOfFirst { it is DesktopGestureAction.TouchCancelAll }
        val summonIdx = all4f.indexOfFirst { it is DesktopGestureAction.SummonHud }
        assertTrue("4f tap during active multi-touch must emit TouchCancelAll then SummonHud, got $all4f", cancelIdx >= 0 && summonIdx > cancelIdx)
    }

    /* ==================== 4. Smooth Scroll, 60Hz Fling & Ctrl+Scroll Fallback (DESKTOP + Trackpad) ==================== */

    @Test
    fun directTouchDesktopAndTrackpadSmoothScrollFlingDecayCancelAndFallbackToDiscreteWithModifiers() {
        for (mode in listOf(DesktopInputMode.DIRECT_TOUCH, DesktopInputMode.TRACKPAD)) {
            val engine = newEngine(mode = mode, touchPinchMode = DesktopTouchPinchMode.DESKTOP, naturalScroll = true, zoom = 1.0f)

            // 4a. Unzoomed 2f fast vertical flick -> SmoothScroll (zero discrete Scroll) + 60Hz inertial fling
            val scrollEvents = buildList {
                addAll(engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 400f, 400f))))
                addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 10, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1)))
                addAll(engine.onEvent(ev(GestureEventType.MOVE, 26, Triple(0, 400f, 365f), Triple(1, 500f, 365f))))
                addAll(engine.onEvent(ev(GestureEventType.MOVE, 42, Triple(0, 400f, 320f), Triple(1, 500f, 320f))))
                addAll(engine.onEvent(ev(GestureEventType.MOVE, 58, Triple(0, 400f, 275f), Triple(1, 500f, 275f))))
            }
            val smoothList = scrollEvents.filterIsInstance<DesktopGestureAction.SmoothScroll>()
            assertTrue("$mode expected SmoothScroll actions, got $scrollEvents", smoothList.isNotEmpty())
            assertFalse(scrollEvents.any { it is DesktopGestureAction.Scroll || it is DesktopGestureAction.TouchEvent })
            val naturalSign = if (smoothList.last().dy1000 > 0) 1 else -1
            assertTrue(smoothList.last().dy1000 != 0)

            engine.onEvent(ev(GestureEventType.POINTER_UP, 64, Triple(0, 400f, 275f), Triple(1, 500f, 275f), actionIndex = 1))
            engine.onEvent(ev(GestureEventType.UP, 70, Triple(0, 400f, 275f)))
            assertTrue("$mode fast 2f release must start inertial fling", engine.hasActiveFling)

            val tick1 = engine.onFlingTick(16L).filterIsInstance<DesktopGestureAction.SmoothScroll>().single()
            val tick2 = engine.onFlingTick(16L).filterIsInstance<DesktopGestureAction.SmoothScroll>().single()
            val tick3 = engine.onFlingTick(16L).filterIsInstance<DesktopGestureAction.SmoothScroll>().single()
            assertEquals(naturalSign > 0, tick1.dy1000 > 0)
            assertTrue(abs(tick2.dy1000) <= abs(tick1.dy1000) && abs(tick3.dy1000) < abs(tick1.dy1000))

            // Instant cancel on next finger DOWN
            engine.onEvent(ev(GestureEventType.DOWN, 200, Triple(0, 400f, 400f)))
            assertFalse("$mode new DOWN must cancel active fling immediately", engine.hasActiveFling)
            assertTrue(engine.onFlingTick(16L).isEmpty())
            engine.onEvent(ev(GestureEventType.UP, 220, Triple(0, 400f, 400f)))

            // Classic scroll flips sign and decays cleanly to rest
            engine.config = engine.config.copy(naturalScroll = false)
            engine.onEvent(ev(GestureEventType.DOWN, 400, Triple(0, 400f, 400f)))
            engine.onEvent(ev(GestureEventType.POINTER_DOWN, 410, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1))
            val classic = engine.onEvent(ev(GestureEventType.MOVE, 426, Triple(0, 400f, 355f), Triple(1, 500f, 355f)))
                .filterIsInstance<DesktopGestureAction.SmoothScroll>()
            assertTrue(classic.isNotEmpty() && (classic.last().dy1000 > 0) != (naturalSign > 0))
            engine.onEvent(ev(GestureEventType.UP, 440, Triple(0, 400f, 355f)))
            var steps = 0
            while (engine.hasActiveFling && steps < 200) {
                engine.onFlingTick(16L)
                steps++
            }
            assertFalse(engine.hasActiveFling)

            // 4b. hasLatchedModifiers == true (Ctrl+Scroll) -> discrete Scroll with zero SmoothScroll & zero fling
            engine.config = engine.config.copy(naturalScroll = true)
            val modScroll = buildList {
                addAll(engine.onEvent(ev(GestureEventType.DOWN, 1000, Triple(0, 400f, 400f)), hasLatchedModifiers = true))
                addAll(engine.onEvent(ev(GestureEventType.POINTER_DOWN, 1010, Triple(0, 400f, 400f), Triple(1, 500f, 400f), actionIndex = 1), hasLatchedModifiers = true))
                addAll(engine.onEvent(ev(GestureEventType.MOVE, 1026, Triple(0, 400f, 350f), Triple(1, 500f, 350f)), hasLatchedModifiers = true))
                addAll(engine.onEvent(ev(GestureEventType.MOVE, 1042, Triple(0, 400f, 300f), Triple(1, 500f, 300f)), hasLatchedModifiers = true))
                addAll(engine.onEvent(ev(GestureEventType.POINTER_UP, 1050, Triple(0, 400f, 300f), Triple(1, 500f, 300f), actionIndex = 1), hasLatchedModifiers = true))
                addAll(engine.onEvent(ev(GestureEventType.UP, 1058, Triple(0, 400f, 300f)), hasLatchedModifiers = true))
            }
            assertTrue(modScroll.contains(DesktopGestureAction.Scroll(5)))
            assertFalse(modScroll.any { it is DesktopGestureAction.SmoothScroll })
            assertFalse(engine.hasActiveFling)
        }
    }

    /* ==================== 5. Direct Touch Latched Modifier Fast-Path ==================== */

    @Test
    fun directTouchWithLatchedModifiersFastPathsToMoveAbsoluteAndClickWithoutTouchEvent() {
        for (pinchMode in listOf(DesktopTouchPinchMode.DESKTOP, DesktopTouchPinchMode.MULTITOUCH)) {
            val engine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, touchPinchMode = pinchMode)
            val all = engine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 600f, 400f)), hasLatchedModifiers = true) +
                engine.onEvent(ev(GestureEventType.UP, 50, Triple(0, 601f, 400f)), hasLatchedModifiers = true)
            assertFalse(all.any { it is DesktopGestureAction.TouchEvent })
            assertEquals(listOf(DesktopGestureAction.MoveAbsolute(600, 400), DesktopGestureAction.Click(1)), all)
        }
    }

    /* ==================== 6. reset() Lifecycle (MULTITOUCH TouchCancelAll & DESKTOP ButtonUp) ==================== */

    @Test
    fun resetEmitsTouchCancelAllInMultitouchAndButtonUpInDesktopDragOnlyWhenActive() {
        val mtEngine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, touchPinchMode = DesktopTouchPinchMode.MULTITOUCH)

        assertTrue("Idle reset must emit nothing", mtEngine.reset().isEmpty())

        mtEngine.onEvent(ev(GestureEventType.DOWN, 0, Triple(0, 500f, 500f)))
        assertTrue(mtEngine.hasPendingTouchCoalesce)
        assertTrue("Buffered reset must not emit TouchCancelAll before BEGIN", mtEngine.reset().isEmpty())
        assertFalse(mtEngine.hasPendingTouchCoalesce)

        mtEngine.onEvent(ev(GestureEventType.DOWN, 100, Triple(0, 500f, 500f)))
        assertEquals(DesktopTouchPhase.BEGIN, (mtEngine.onTouchCoalesceTimeout(140).single() as DesktopGestureAction.TouchEvent).phase)
        assertEquals(listOf(DesktopGestureAction.TouchCancelAll), mtEngine.reset())
        assertTrue("Second reset after cancel must emit nothing", mtEngine.reset().isEmpty())

        mtEngine.onEvent(ev(GestureEventType.DOWN, 300, Triple(0, 500f, 500f)))
        mtEngine.onTouchCoalesceTimeout(340)
        assertEquals(listOf(DesktopGestureAction.TouchCancelAll), mtEngine.onEvent(ev(GestureEventType.CANCEL, 360, Triple(0, 500f, 500f))))

        val dtEngine = newEngine(mode = DesktopInputMode.DIRECT_TOUCH, touchPinchMode = DesktopTouchPinchMode.DESKTOP)
        assertTrue(dtEngine.reset().isEmpty())
        dtEngine.onEvent(ev(GestureEventType.DOWN, 400, Triple(0, 500f, 500f)))
        assertTrue("Pre-drag reset must emit nothing", dtEngine.reset().isEmpty())
        dtEngine.onEvent(ev(GestureEventType.DOWN, 500, Triple(0, 500f, 500f)))
        assertTrue(dtEngine.onEvent(ev(GestureEventType.MOVE, 520, Triple(0, 540f, 500f))).contains(DesktopGestureAction.ButtonDown(1)))
        assertEquals(listOf(DesktopGestureAction.ButtonUp(1)), dtEngine.reset())
        assertTrue(dtEngine.reset().isEmpty())
    }

    /* ==================== 8. Stylus Mapping ==================== */

    @Test
    fun stylusMotionEventsMapPressureTiltEraserBarrelButtonsAndHoverExitAccurately() {
        val vp = DesktopViewportState(zoom = 1.0f)

        val hover = obtainStylusEvent(MotionEvent.ACTION_HOVER_MOVE, 640f, 360f, pressure = 0f, tiltRad = 0f)
        try {
            assertTrue(DesktopGestureEngine.isPeripheralMotionEvent(hover))
            val actions = DesktopGestureEngine.mapPeripheralMotionEvent(hover, 1280, 720, 1280, 720, vp)
            val stylus = actions.filterIsInstance<DesktopGestureAction.StylusEvent>().single()
            assertTrue((stylus.flags and DesktopStylusFlags.IN_RANGE) != 0)
            assertEquals(0, stylus.flags and (DesktopStylusFlags.TIP or DesktopStylusFlags.ERASER or DesktopStylusFlags.BTN1 or DesktopStylusFlags.BTN2))
            assertEquals(0, stylus.pressure)
            assertEquals(0, stylus.tiltX)
            assertEquals(0, stylus.tiltY)
            assertCoordFp16Approx(640, stylus.xFp16)
            assertCoordFp16Approx(360, stylus.yFp16)
        } finally {
            hover.recycle()
        }

        val contact = obtainStylusEvent(
            MotionEvent.ACTION_DOWN, 320f, 180f, MotionEvent.TOOL_TYPE_STYLUS,
            pressure = 0.5f, tiltRad = 0.6f, orientationRad = (PI / 2.0).toFloat(),
            buttonState = MotionEvent.BUTTON_STYLUS_PRIMARY,
        )
        try {
            val stylus = DesktopGestureEngine.mapPeripheralMotionEvent(contact, 1280, 720, 1280, 720, vp)
                .filterIsInstance<DesktopGestureAction.StylusEvent>().single()
            assertEquals(
                DesktopStylusFlags.IN_RANGE or DesktopStylusFlags.TIP or DesktopStylusFlags.BTN1,
                stylus.flags,
            )
            assertTrue("Expected ~32768 pressure, got ${stylus.pressure}", stylus.pressure in 32000..33500)
            assertTrue(stylus.tiltX in -64..63 && stylus.tiltY in -64..63 && abs(stylus.tiltX) >= 15)
            assertCoordFp16Approx(320, stylus.xFp16)
            assertCoordFp16Approx(180, stylus.yFp16)
        } finally {
            contact.recycle()
        }

        val eraser = obtainStylusEvent(
            MotionEvent.ACTION_MOVE, 400f, 200f, MotionEvent.TOOL_TYPE_ERASER,
            pressure = 1.5f, tiltRad = 1.4f, orientationRad = 0f,
            buttonState = MotionEvent.BUTTON_STYLUS_SECONDARY,
        )
        try {
            assertTrue(DesktopGestureEngine.isPeripheralMotionEvent(eraser))
            val stylus = DesktopGestureEngine.mapPeripheralMotionEvent(eraser, 1280, 720, 1280, 720, vp)
                .filterIsInstance<DesktopGestureAction.StylusEvent>().single()
            assertEquals(
                DesktopStylusFlags.IN_RANGE or DesktopStylusFlags.ERASER or DesktopStylusFlags.TIP or DesktopStylusFlags.BTN2,
                stylus.flags,
            )
            assertEquals(65535, stylus.pressure)
            assertTrue(stylus.tiltX in -64..63 && stylus.tiltY in -64..63 && abs(stylus.tiltY) >= 40)
        } finally {
            eraser.recycle()
        }

        val up = obtainStylusEvent(MotionEvent.ACTION_UP, 320f, 180f, pressure = 0f)
        try {
            val stylus = DesktopGestureEngine.mapPeripheralMotionEvent(up, 1280, 720, 1280, 720, vp)
                .filterIsInstance<DesktopGestureAction.StylusEvent>().single()
            assertTrue((stylus.flags and DesktopStylusFlags.IN_RANGE) != 0)
            assertEquals(0, stylus.flags and DesktopStylusFlags.TIP)
            assertEquals(0, stylus.pressure)
        } finally {
            up.recycle()
        }

        val hoverExit = obtainStylusEvent(MotionEvent.ACTION_HOVER_EXIT, 320f, 180f, pressure = 0f)
        try {
            val stylus = DesktopGestureEngine.mapPeripheralMotionEvent(hoverExit, 1280, 720, 1280, 720, vp)
                .filterIsInstance<DesktopGestureAction.StylusEvent>().single()
            assertEquals("HOVER_EXIT must clear IN_RANGE", 0, stylus.flags and DesktopStylusFlags.IN_RANGE)
            assertEquals(0, stylus.flags and DesktopStylusFlags.TIP)
            assertEquals(0, stylus.pressure)
        } finally {
            hoverExit.recycle()
        }
    }

    /* ==================== 8. Compose UI Tests @ 360dp / 1.3x Font Scale ==================== */

    @Test
    fun inputSettingsScreenRendersTwoTouchModeChipsWithoutClippingAndInvokesCallback() {
        val stateHolder = mutableStateOf(AegisUiState())
        val pinchSelections = mutableListOf<String>()

        setNarrowContent {
            InputSettingsScreen(
                state = stateHolder.value,
                onBack = {},
                onSetDesktopTouchPinchMode = { id ->
                    pinchSelections.add(id)
                    stateHolder.value = stateHolder.value.copy(desktopTouchPinchMode = id)
                },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        rule.onNodeWithTag("settings_touch_pinch_desktop").performScrollTo().assertIsSelected()
        rule.onNodeWithTag("settings_touch_pinch_multitouch").performScrollTo().assertIsNotSelected()

        val expectedChips = listOf(
            "settings_touch_pinch_multitouch" to DesktopTouchPinchMode.MULTITOUCH.id,
            "settings_touch_pinch_desktop" to DesktopTouchPinchMode.DESKTOP.id,
        )
        for ((chipTag, id) in expectedChips) {
            assertWithinViewportWidth(chipTag, rootBounds)
            assertSingleLineNotEllipsized("${chipTag}_label")
            rule.onNodeWithTag(chipTag).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(chipTag).assertIsSelected()
            assertEquals(id, pinchSelections.last())
        }
        assertEquals(listOf("multitouch", "desktop"), pinchSelections)
        rule.onAllNodesWithText("Stylus", substring = true, ignoreCase = true).assertCountEquals(0)
    }

    @Test
    fun desktopGestureGuideDialogRendersUpdatedDirectTouchAndFourFingerRowsWithoutJargonAt360dp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        var dismissed = 0

        setNarrowContent {
            DesktopGestureGuideDialog(onDismiss = { dismissed++ })
        }

        rule.onNodeWithTag("desktop_gesture_guide_dialog").assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_direct_tap)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_direct_drag)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_4f_tap)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_4f_tap_desc)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_pinch_desc)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.desktop_guide_peripheral_desc)).performScrollTo().assertIsDisplayed()

        // 450ms long-press right-click appears twice: once under Trackpad and once under Direct Touch
        rule.onAllNodesWithText(ctx.getString(R.string.desktop_guide_long_press)).assertCountEquals(2)
        rule.onAllNodesWithText(ctx.getString(R.string.desktop_guide_2f_tap)).assertCountEquals(2)

        for (jargon in listOf("XI2", "XInput2", "lorieTouch", "XTEST", "HWC", "fp16", "GTK3")) {
            rule.onAllNodesWithText(jargon, substring = true, ignoreCase = true).assertCountEquals(0)
        }

        rule.onNodeWithTag("desktop_gesture_guide_close").performClick()
        rule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun desktopInputControllerSyncsPointerOnTouchBeginEndAndStylusTipTransitionsOnly() {
        var desktopState = io.github.beingnoability.aegisbox.ui.DesktopUiState(
            desktopWidth = 1920,
            desktopHeight = 1080,
            pointerX = 960,
            pointerY = 540,
        )
        var stateUpdates = 0
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val ctrl = io.github.beingnoability.aegisbox.ui.DesktopInputController(
            scope = scope,
            displayHandleProvider = { 42L },
            desktopStateProvider = { desktopState },
            updateDesktop = { fn ->
                val next = fn(desktopState)
                if (next != desktopState) {
                    desktopState = next
                    stateUpdates++
                }
            },
            onStatusBanner = {},
            desktopInputDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            sendPointerMoveFn = { _, _, _ -> },
            sendPointerButtonFn = { _, _, _ -> },
            sendKeyEventFn = { _, _, _, _ -> },
            setClipboardFn = { _, _ -> true },
            setClipboardSyncFn = { _, _ -> true },
            sendSmoothScrollFn = { _, _, _ -> },
            sendTouchEventFn = { _, _, _, _, _ -> },
            sendStylusEventFn = { _, _, _, _, _, _, _, _ -> },
        )

        // Touch BEGIN updates pointerX/Y (for IME push-up & trackpad continuity)
        ctrl.sendTouchEvent(0, io.github.beingnoability.aegisbox.core.NativeDisplayBridge.TOUCH_PHASE_BEGIN, 320 shl 16, 900 shl 16)
        assertEquals(320, desktopState.pointerX)
        assertEquals(900, desktopState.pointerY)
        assertEquals(1, stateUpdates)

        // Touch UPDATE must NOT churn StateFlow
        ctrl.sendTouchEvent(0, io.github.beingnoability.aegisbox.core.NativeDisplayBridge.TOUCH_PHASE_UPDATE, 400 shl 16, 920 shl 16)
        assertEquals(320, desktopState.pointerX)
        assertEquals(1, stateUpdates)

        // Touch END syncs final lift position
        ctrl.sendTouchEvent(0, io.github.beingnoability.aegisbox.core.NativeDisplayBridge.TOUCH_PHASE_END, 500 shl 16, 950 shl 16)
        assertEquals(500, desktopState.pointerX)
        assertEquals(950, desktopState.pointerY)
        assertEquals(2, stateUpdates)

        // Stylus hover does NOT churn StateFlow; tip-down & tip-up sync pointerX/Y; out-of-range cancel never snaps to (0,0)
        val inRange = io.github.beingnoability.aegisbox.core.NativeDisplayBridge.STYLUS_FLAG_IN_RANGE
        val tip = io.github.beingnoability.aegisbox.core.NativeDisplayBridge.STYLUS_FLAG_TIP
        ctrl.sendStylusEvent(inRange, 0, 0, 0, 0, 100 shl 16, 100 shl 16)
        assertEquals(2, stateUpdates)
        ctrl.sendStylusEvent(inRange or tip, 30000, 0, 0, 0, 640 shl 16, 880 shl 16)
        assertEquals(640, desktopState.pointerX)
        assertEquals(880, desktopState.pointerY)
        assertEquals(3, stateUpdates)
        ctrl.sendStylusEvent(inRange or tip, 35000, 0, 0, 0, 700 shl 16, 890 shl 16)
        assertEquals(3, stateUpdates) // Dragging with tip down does not churn StateFlow
        ctrl.sendStylusEvent(inRange, 0, 0, 0, 0, 720 shl 16, 910 shl 16)
        assertEquals(720, desktopState.pointerX)
        assertEquals(910, desktopState.pointerY)
        assertEquals(4, stateUpdates)
        ctrl.sendStylusEvent(0, 0, 0, 0, 0, 0, 0) // Hover exit / cancel -> zero snap to (0, 0)
        assertEquals(720, desktopState.pointerX)
        assertEquals(910, desktopState.pointerY)
        assertEquals(4, stateUpdates)
    }
}
