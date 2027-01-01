package io.github.beingnoability.aegisbox.ui.workspace

import android.view.InputDevice
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class DesktopInputMode(val id: String) {
    TRACKPAD("trackpad"),
    DIRECT_TOUCH("direct"),
    ;

    companion object {
        fun fromId(id: String?): DesktopInputMode =
            entries.firstOrNull { it.id == id } ?: TRACKPAD
    }
}

enum class DesktopCanvasOrientation(val id: String) {
    LANDSCAPE("landscape"),
    PORTRAIT("portrait"),
    MATCH_WINDOW("window"),
    ;

    companion object {
        fun fromId(id: String?): DesktopCanvasOrientation =
            entries.firstOrNull { it.id == id } ?: LANDSCAPE
    }
}

enum class DesktopOrientationMode(val id: String) {
    AUTO("auto"),
    LANDSCAPE("landscape"),
    PORTRAIT("portrait"),
    SENSOR("sensor"),
    ;

    companion object {
        fun fromId(id: String?, default: DesktopOrientationMode = AUTO): DesktopOrientationMode =
            entries.firstOrNull { it.id == id } ?: default
    }
}

enum class DesktopHudStyle(val id: String) {
    EDGE_TAB("edge_tab"),
    BALL("ball"),
    HIDDEN("hidden"),
    ;

    companion object {
        fun fromId(id: String?): DesktopHudStyle =
            entries.firstOrNull { it.id == id } ?: EDGE_TAB
    }
}

enum class DesktopHudActionId(val id: String, val defaultPinned: Boolean) {
    FULLSCREEN("fullscreen", true),
    ROTATE("rotate", true),
    INPUT_MODE("input_mode", true),
    KEYBOARD("keyboard", true),
    EXTRA_KEYS("extra_keys", true),
    PASTE("paste", true),
    CLIPBOARD_SYNC("clipboard_sync", false),
    SEND_FILE("send_file", false),
    EXPORT_FILE("export_file", false),
    FPS("fps", false),
    ;

    companion object {
        fun fromId(id: String?): DesktopHudActionId? =
            entries.firstOrNull { it.id == id }
    }
}

object DesktopHudPolicy {
    const val MIN_PINNED_ACTIONS = 2
    const val MAX_PINNED_ACTIONS = 8
    const val DEFAULT_ANCHOR_EDGE = "right"
    const val DEFAULT_ANCHOR_Y_FRACTION = 0.38f
    const val MIN_ANCHOR_Y_FRACTION = 0.12f
    const val MAX_ANCHOR_Y_FRACTION = 0.85f

    val DEFAULT_QUICK_ACTIONS: List<DesktopHudActionId> =
        DesktopHudActionId.entries.filter { it.defaultPinned }

    fun normalizeAnchorEdge(edge: String?): String =
        if (edge == "left") "left" else DEFAULT_ANCHOR_EDGE

    fun normalizeAnchorY(yFraction: Float): Float =
        if (yFraction.isFinite()) yFraction.coerceIn(MIN_ANCHOR_Y_FRACTION, MAX_ANCHOR_Y_FRACTION)
        else DEFAULT_ANCHOR_Y_FRACTION

    /**
     * Resolves persisted `desktopHudQuickActions` into canonical ordered actions.
     * An empty list represents the default 6 essentials; non-empty lists are validated
     * against known IDs and bounded to `[MIN_PINNED_ACTIONS..MAX_PINNED_ACTIONS]`.
     */
    fun resolveQuickActions(savedIds: List<String>): List<DesktopHudActionId> {
        if (savedIds.isEmpty()) return DEFAULT_QUICK_ACTIONS
        val selected = savedIds.mapNotNull { DesktopHudActionId.fromId(it) }.toSet()
        val ordered = DesktopHudActionId.entries.filter { it in selected }.take(MAX_PINNED_ACTIONS)
        return if (ordered.size >= MIN_PINNED_ACTIONS) ordered else DEFAULT_QUICK_ACTIONS
    }

    /**
     * Toggles [actionId] in [currentSavedIds]. Returns the new persisted ID list, or `null`
     * if toggling would violate `[MIN_PINNED_ACTIONS..MAX_PINNED_ACTIONS]` or [actionId] is invalid.
     */
    fun toggleQuickAction(currentSavedIds: List<String>, actionId: String): List<String>? {
        val target = DesktopHudActionId.fromId(actionId) ?: return null
        val cur = resolveQuickActions(currentSavedIds).toMutableSet()
        if (target in cur) {
            if (cur.size <= MIN_PINNED_ACTIONS) return null
            cur.remove(target)
        } else {
            if (cur.size >= MAX_PINNED_ACTIONS) return null
            cur.add(target)
        }
        val next = DesktopHudActionId.entries.filter { it in cur }
        return if (next == DEFAULT_QUICK_ACTIONS) emptyList() else next.map { it.id }
    }
}

enum class ThreeFingerTapAction(val id: String) {
    MIDDLE_CLICK("middle_click"),
    OPEN_HUD("open_hud"),
    DISABLED("disabled"),
    ;

    companion object {
        fun fromId(id: String?): ThreeFingerTapAction =
            entries.firstOrNull { it.id == id } ?: MIDDLE_CLICK
    }
}

enum class DesktopTouchPinchMode(val id: String) {
    /** Desktop-compatible core pointer touch (double-tap snap, long-press right-click, reliable DnD, 2f smooth scroll + pinch magnify). */
    DESKTOP("desktop"),
    /** Raw native XInput2 multi-touch passthrough (1..10 fingers for touch-native browsers, Krita, and multi-touch apps). */
    MULTITOUCH("multitouch");

    companion object {
        /** Legacy "auto" and "magnify" values migrate cleanly to [DESKTOP]. */
        fun fromId(id: String?): DesktopTouchPinchMode =
            if (id == MULTITOUCH.id) MULTITOUCH else DESKTOP
    }
}

object DesktopTouchPhase {
    const val BEGIN = 0
    const val UPDATE = 1
    const val END = 2
    const val CANCEL_ALL = 3
}

object DesktopStylusFlags {
    const val IN_RANGE = 0x01
    const val ERASER = 0x02
    const val TIP = 0x04
    const val BTN1 = 0x08
    const val BTN2 = 0x10
}

data class DesktopGestureConfig(
    val mode: DesktopInputMode = DesktopInputMode.TRACKPAD,
    val sensitivity: Float = 1.0f,
    val naturalScroll: Boolean = true,
    val trackpadZeroLatencyTap: Boolean = false,
    val threeFingerTapAction: ThreeFingerTapAction = ThreeFingerTapAction.MIDDLE_CLICK,
    val touchPinchMode: DesktopTouchPinchMode = DesktopTouchPinchMode.DESKTOP,
)

enum class GestureEventType { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

data class GesturePointer(
    val id: Int,
    val x: Float,
    val y: Float,
)

data class GestureEvent(
    val type: GestureEventType,
    val eventTimeMs: Long,
    val pointers: List<GesturePointer>,
    val actionIndex: Int = 0,
) {
    companion object {
        fun fromMotionEvent(event: MotionEvent): GestureEvent {
            val type = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> GestureEventType.DOWN
                MotionEvent.ACTION_POINTER_DOWN -> GestureEventType.POINTER_DOWN
                MotionEvent.ACTION_MOVE -> GestureEventType.MOVE
                MotionEvent.ACTION_POINTER_UP -> GestureEventType.POINTER_UP
                MotionEvent.ACTION_UP -> GestureEventType.UP
                else -> GestureEventType.CANCEL
            }
            val list = ArrayList<GesturePointer>(event.pointerCount)
            for (i in 0 until event.pointerCount) {
                list.add(GesturePointer(event.getPointerId(i), event.getX(i), event.getY(i)))
            }
            return GestureEvent(type, event.eventTime, list, event.actionIndex)
        }
    }
}

sealed interface DesktopGestureAction {
    data class MoveAbsolute(val x: Int, val y: Int) : DesktopGestureAction
    data class MoveRelative(val dx: Float, val dy: Float) : DesktopGestureAction
    data class ButtonDown(val button: Int) : DesktopGestureAction
    data class ButtonUp(val button: Int) : DesktopGestureAction
    data class Click(val button: Int) : DesktopGestureAction
    data class Scroll(val button: Int) : DesktopGestureAction
    data class SmoothScroll(val dx1000: Int, val dy1000: Int) : DesktopGestureAction
    data class TouchEvent(val touchId: Int, val phase: Int, val xFp16: Int, val yFp16: Int) : DesktopGestureAction
    data object TouchCancelAll : DesktopGestureAction
    data class StylusEvent(
        val flags: Int,
        val pressure: Int,
        val tiltX: Int,
        val tiltY: Int,
        val rotation: Int,
        val xFp16: Int,
        val yFp16: Int,
    ) : DesktopGestureAction
    data class PinchZoom(val scaleFactor: Float, val focusX: Float, val focusY: Float) : DesktopGestureAction
    data class ViewportPan(val dx: Float, val dy: Float) : DesktopGestureAction
    data class LongPressFeedback(val screenX: Float, val screenY: Float) : DesktopGestureAction
    data object FlushDeferredTap : DesktopGestureAction
    data object SummonHud : DesktopGestureAction
}

enum class PeripheralEventType {
    HOVER_MOVE, HOVER_EXIT, MOVE, BUTTON_PRESS, BUTTON_RELEASE, DOWN, UP, SCROLL, CANCEL,
}

data class PeripheralPointerEvent(
    val type: PeripheralEventType,
    val x: Float,
    val y: Float,
    val actionButton: Int = 0,
    val buttonState: Int = 0,
    val vScroll: Float = 0f,
    val hScroll: Float = 0f,
    val isStylus: Boolean = false,
    val pressure: Float = 0f,
    val tilt: Float = 0f,
    val orientation: Float = 0f,
    val isEraser: Boolean = false,
)

/**
 * Projects a SurfaceView screen coordinate `(sx, sy)` into clamped 16.16 fixed-point desktop
 * coordinates using exact unrounded float origin/scale derived from [ViewportTransform].
 */
fun screenToDesktopFp16(
    sx: Float,
    sy: Float,
    desktopW: Int,
    desktopH: Int,
    viewW: Int,
    viewH: Int,
    viewport: DesktopViewportState = DesktopViewportState(),
): Pair<Int, Int> {
    val dw = desktopW.coerceAtLeast(1)
    val dh = desktopH.coerceAtLeast(1)
    val (ox, oy) = ViewportTransform.desktopToScreen(0, 0, dw, dh, viewW, viewH, viewport)
    val (ex, ey) = ViewportTransform.desktopToScreen(dw, dh, dw, dh, viewW, viewH, viewport)
    val spanX = (ex - ox).takeIf { it.isFinite() && it > 0f } ?: dw.toFloat()
    val spanY = (ey - oy).takeIf { it.isFinite() && it > 0f } ?: dh.toFloat()
    val safeSx = if (sx.isFinite()) sx else ox
    val safeSy = if (sy.isFinite()) sy else oy
    val fx = (((safeSx - ox).toDouble() / spanX.toDouble()) * dw.toDouble()).coerceIn(0.0, (dw - 1).toDouble())
    val fy = (((safeSy - oy).toDouble() / spanY.toDouble()) * dh.toDouble()).coerceIn(0.0, (dh - 1).toDouble())
    val maxXFp16 = (dw - 1) * 65536
    val maxYFp16 = (dh - 1) * 65536
    return (fx * 65536.0).roundToInt().coerceIn(0, maxXFp16) to (fy * 65536.0).roundToInt().coerceIn(0, maxYFp16)
}

internal fun pixelsToSmoothScroll1000(deltaPx: Float, density: Float, naturalScroll: Boolean): Float {
    if (!deltaPx.isFinite()) return 0f
    val sign = if (naturalScroll) -1f else 1f
    val unitPx = DesktopNativeTouchEngine.SCROLL_PIXELS_PER_UNIT_DP * density.coerceAtLeast(0.5f)
    return (deltaPx / unitPx) * 1000f * sign
}

internal fun drainDiscreteScrollAxis(
    accum: Float, scrollStepPx: Float, naturalScroll: Boolean, isVertical: Boolean,
    out: MutableList<DesktopGestureAction>,
): Float {
    var rem = accum
    while (abs(rem) >= scrollStepPx) {
        val pos = rem > 0f
        val btn = if (isVertical) {
            if (naturalScroll) (if (pos) 4 else 5) else (if (pos) 5 else 4)
        } else {
            if (naturalScroll) (if (pos) 6 else 7) else (if (pos) 7 else 6)
        }
        out.add(DesktopGestureAction.Scroll(btn))
        rem += if (pos) -scrollStepPx else scrollStepPx
    }
    return rem
}

fun isPeripheralMotionEvent(event: MotionEvent): Boolean {
    if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return true
    if (event.pointerCount > 0) {
        val tool = event.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_STYLUS ||
            tool == MotionEvent.TOOL_TYPE_ERASER ||
            tool == MotionEvent.TOOL_TYPE_MOUSE
        ) {
            return true
        }
    }
    return false
}

fun mapAndroidMouseButtonToX11(button: Int): Int? = when (button) {
    MotionEvent.BUTTON_PRIMARY -> 1
    MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_STYLUS_PRIMARY -> 3
    MotionEvent.BUTTON_TERTIARY, MotionEvent.BUTTON_STYLUS_SECONDARY -> 2
    MotionEvent.BUTTON_BACK -> 8
    MotionEvent.BUTTON_FORWARD -> 9
    else -> null
}

fun mapPeripheralMotionEvent(
    event: MotionEvent,
    desktopW: Int,
    desktopH: Int,
    viewW: Int,
    viewH: Int,
    viewport: DesktopViewportState = DesktopViewportState(),
): List<DesktopGestureAction> {
    val type = when (event.actionMasked) {
        MotionEvent.ACTION_HOVER_MOVE -> PeripheralEventType.HOVER_MOVE
        MotionEvent.ACTION_HOVER_EXIT -> PeripheralEventType.HOVER_EXIT
        MotionEvent.ACTION_MOVE -> PeripheralEventType.MOVE
        MotionEvent.ACTION_BUTTON_PRESS -> PeripheralEventType.BUTTON_PRESS
        MotionEvent.ACTION_BUTTON_RELEASE -> PeripheralEventType.BUTTON_RELEASE
        MotionEvent.ACTION_DOWN -> PeripheralEventType.DOWN
        MotionEvent.ACTION_UP -> PeripheralEventType.UP
        MotionEvent.ACTION_SCROLL -> PeripheralEventType.SCROLL
        MotionEvent.ACTION_CANCEL -> PeripheralEventType.CANCEL
        else -> return emptyList()
    }
    val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
    val isEraser = tool == MotionEvent.TOOL_TYPE_ERASER
    val isStylus = tool == MotionEvent.TOOL_TYPE_STYLUS || isEraser
    return mapPeripheralPointerEvent(
        PeripheralPointerEvent(
            type = type,
            x = event.x,
            y = event.y,
            actionButton = event.actionButton,
            buttonState = event.buttonState,
            vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL),
            hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL),
            isStylus = isStylus,
            pressure = if (isStylus && event.pointerCount > 0) event.pressure else 0f,
            tilt = if (isStylus && event.pointerCount > 0) event.getAxisValue(MotionEvent.AXIS_TILT) else 0f,
            orientation = if (isStylus && event.pointerCount > 0) event.orientation else 0f,
            isEraser = isEraser,
        ),
        desktopW,
        desktopH,
        viewW,
        viewH,
        viewport,
    )
}

private fun mapStylusPointerEvent(
    event: PeripheralPointerEvent,
    desktopW: Int,
    desktopH: Int,
    viewW: Int,
    viewH: Int,
    viewport: DesktopViewportState,
): List<DesktopGestureAction> {
    if (event.type == PeripheralEventType.SCROLL) return emptyList()
    val (xFp16, yFp16) = screenToDesktopFp16(event.x, event.y, desktopW, desktopH, viewW, viewH, viewport)
    val inRange = event.type != PeripheralEventType.HOVER_EXIT && event.type != PeripheralEventType.CANCEL
    val tipDown = event.type == PeripheralEventType.DOWN || event.type == PeripheralEventType.MOVE
    val effectiveButtons = when (event.type) {
        PeripheralEventType.HOVER_EXIT, PeripheralEventType.CANCEL -> 0
        PeripheralEventType.BUTTON_PRESS -> event.buttonState or event.actionButton
        PeripheralEventType.BUTTON_RELEASE -> event.buttonState and event.actionButton.inv()
        else -> event.buttonState
    }
    var flags = 0
    if (inRange) flags = flags or DesktopStylusFlags.IN_RANGE
    if (event.isEraser) flags = flags or DesktopStylusFlags.ERASER
    if (tipDown) flags = flags or DesktopStylusFlags.TIP
    if ((effectiveButtons and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) flags = flags or DesktopStylusFlags.BTN1
    if ((effectiveButtons and MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) flags = flags or DesktopStylusFlags.BTN2

    val safePressure = if (event.pressure.isFinite()) event.pressure.coerceIn(0f, 1f) else 0f
    val pressure = if (tipDown) {
        val scaled = (safePressure * 65535f).roundToInt()
        if (scaled == 0) 32768 else scaled
    } else {
        0
    }
    val safeTilt = if (event.tilt.isFinite()) event.tilt.coerceIn(0f, 1.57f) else 0f
    val safeOri = if (event.orientation.isFinite()) event.orientation else 0f
    val tiltDeg = Math.toDegrees(safeTilt.toDouble())
    val tiltX = (tiltDeg * sin(safeOri.toDouble())).roundToInt().coerceIn(-64, 63)
    val tiltY = (-tiltDeg * cos(safeOri.toDouble())).roundToInt().coerceIn(-64, 63)
    val rotation = Math.toDegrees(safeOri.toDouble()).roundToInt().coerceIn(-900, 899)
    return listOf(DesktopGestureAction.StylusEvent(flags, pressure, tiltX, tiltY, rotation, xFp16, yFp16))
}

fun mapPeripheralPointerEvent(
    event: PeripheralPointerEvent,
    desktopW: Int,
    desktopH: Int,
    viewW: Int,
    viewH: Int,
    viewport: DesktopViewportState = DesktopViewportState(),
): List<DesktopGestureAction> {
    if (event.isStylus) {
        return mapStylusPointerEvent(event, desktopW, desktopH, viewW, viewH, viewport)
    }
    val (dx, dy) = ViewportTransform.screenToDesktop(event.x, event.y, desktopW, desktopH, viewW, viewH, viewport)
    return when (event.type) {
        PeripheralEventType.HOVER_MOVE, PeripheralEventType.MOVE -> listOf(DesktopGestureAction.MoveAbsolute(dx, dy))
        PeripheralEventType.HOVER_EXIT -> emptyList()
        PeripheralEventType.BUTTON_PRESS -> {
            val btn = mapAndroidMouseButtonToX11(event.actionButton) ?: return emptyList()
            listOf(DesktopGestureAction.MoveAbsolute(dx, dy), DesktopGestureAction.ButtonDown(btn))
        }
        PeripheralEventType.BUTTON_RELEASE -> {
            val btn = mapAndroidMouseButtonToX11(event.actionButton) ?: return emptyList()
            listOf(DesktopGestureAction.MoveAbsolute(dx, dy), DesktopGestureAction.ButtonUp(btn))
        }
        PeripheralEventType.DOWN, PeripheralEventType.UP, PeripheralEventType.CANCEL -> emptyList()
        PeripheralEventType.SCROLL -> buildList {
            if (event.vScroll != 0f) {
                val btn = if (event.vScroll > 0f) 4 else 5
                repeat(abs(event.vScroll).roundToInt().coerceIn(1, 5)) { add(DesktopGestureAction.Scroll(btn)) }
            }
            if (event.hScroll != 0f) {
                val btn = if (event.hScroll < 0f) 6 else 7
                repeat(abs(event.hScroll).roundToInt().coerceIn(1, 5)) { add(DesktopGestureAction.Scroll(btn)) }
            }
        }
    }
}
