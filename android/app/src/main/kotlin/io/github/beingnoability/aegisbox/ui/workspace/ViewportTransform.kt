package io.github.beingnoability.aegisbox.ui.workspace

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Exact integer crop, float scale, and parent-space position parameters for Android API 31+
 * `ASurfaceTransaction_setCrop` + `ASurfaceTransaction_setScale` + `ASurfaceTransaction_setPosition`.
 *
 * SurfaceFlinger maps local buffer pixel `(bx, by)` clipped to `[cropL..cropR, cropT..cropB]`
 * onto parent SurfaceView coordinate `(posX + bx * scaleX, posY + by * scaleY)`.
 */
data class HwcViewportRect(
    val cropL: Int,
    val cropT: Int,
    val cropR: Int,
    val cropB: Int,
    val scaleX: Float,
    val scaleY: Float,
    val posX: Int,
    val posY: Int,
)

/**
 * Immutable HWC desktop viewport transform state.
 *
 * - [zoom] is clamped to `[1.0f..4.0f]`.
 * - [panX] / [panY] are signed screen-pixel translations from the centered zoomed origin.
 * - [imeOffsetY] is a signed vertical screen-pixel push-up offset (`<= 0f` moves desktop upward
 *   so the cursor remains visible above an active soft keyboard or extra-keys bar).
 */
data class DesktopViewportState(
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val imeOffsetY: Float = 0f,
) {
    val isZoomed: Boolean get() = zoom > ZOOM_EPSILON

    companion object {
        const val MIN_ZOOM = 1.0f
        const val MAX_ZOOM = 4.0f
        const val ZOOM_EPSILON = 1.01f
    }
}

/**
 * Pure-Kotlin HWC viewport geometry & bidirectional pointer coordinate math (100% JVM unit-testable).
 */
object ViewportTransform {
    private const val SAME_ASPECT_SNAP_TOLERANCE = 0.005f
    private const val MAX_IME_PUSH_RATIO = 0.85f

    private data class ResolvedTransform(
        val scaleX: Float,
        val scaleY: Float,
        val originX: Float,
        val originY: Float,
        val centerOriginX: Float,
        val centerOriginY: Float,
        val maxPanX: Float,
        val maxPanY: Float,
        val clampedZoom: Float,
        val clampedPanX: Float,
        val clampedPanY: Float,
        val clampedImeOffsetY: Float,
    )

    private fun baseScales(
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
    ): Pair<Float, Float> {
        val dw = desktopW.coerceAtLeast(1).toFloat()
        val dh = desktopH.coerceAtLeast(1).toFloat()
        val vw = viewW.coerceAtLeast(1).toFloat()
        val vh = viewH.coerceAtLeast(1).toFloat()
        val desktopAspect = dw / dh
        val viewAspect = vw / vh
        val relDiff = abs(desktopAspect - viewAspect) / viewAspect.coerceAtLeast(0.001f)
        return if (relDiff <= SAME_ASPECT_SNAP_TOLERANCE) {
            // Exact aspect match within even-alignment rounding (<= 2px): eliminate 1px seam.
            (vw / dw) to (vh / dh)
        } else {
            val fit = minOf(vw / dw, vh / dh)
            fit to fit
        }
    }

    private fun resolve(
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState,
    ): ResolvedTransform {
        val dw = desktopW.coerceAtLeast(1).toFloat()
        val dh = desktopH.coerceAtLeast(1).toFloat()
        val vw = viewW.coerceAtLeast(1).toFloat()
        val vh = viewH.coerceAtLeast(1).toFloat()

        val rawZoom = if (state.zoom.isFinite()) state.zoom else 1f
        val clampedZoom = rawZoom.coerceIn(DesktopViewportState.MIN_ZOOM, DesktopViewportState.MAX_ZOOM)
        val (baseX, baseY) = baseScales(desktopW, desktopH, viewW, viewH)
        val effScaleX = baseX * clampedZoom
        val effScaleY = baseY * clampedZoom

        val scaledW = dw * effScaleX
        val scaledH = dh * effScaleY
        val centerOriginX = (vw - scaledW) * 0.5f
        val centerOriginY = (vh - scaledH) * 0.5f

        val maxPanX = ((scaledW - vw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - vh) * 0.5f).coerceAtLeast(0f)
        val rawPanX = if (state.panX.isFinite()) state.panX else 0f
        val rawPanY = if (state.panY.isFinite()) state.panY else 0f
        val clampedPanX = rawPanX.coerceIn(-maxPanX, maxPanX)
        val clampedPanY = rawPanY.coerceIn(-maxPanY, maxPanY)

        val rawImeY = if (state.imeOffsetY.isFinite()) state.imeOffsetY else 0f
        val clampedImeY = rawImeY.coerceIn(-(vh * MAX_IME_PUSH_RATIO), 0f)

        return ResolvedTransform(
            scaleX = effScaleX,
            scaleY = effScaleY,
            originX = centerOriginX + clampedPanX,
            originY = centerOriginY + clampedPanY + clampedImeY,
            centerOriginX = centerOriginX,
            centerOriginY = centerOriginY,
            maxPanX = maxPanX,
            maxPanY = maxPanY,
            clampedZoom = clampedZoom,
            clampedPanX = clampedPanX,
            clampedPanY = clampedPanY,
            clampedImeOffsetY = clampedImeY,
        )
    }

    /**
     * Computes exact HWC `setCrop / setScale / setPosition` parameters for `nativeUpdateViewport`.
     */
    fun computeHwcViewport(
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
    ): HwcViewportRect {
        val dw = desktopW.coerceAtLeast(1)
        val dh = desktopH.coerceAtLeast(1)
        val vw = viewW.coerceAtLeast(1)
        val vh = viewH.coerceAtLeast(1)
        val t = resolve(dw, dh, vw, vh, state)

        val cropL = floor((0f - t.originX) / t.scaleX).toInt().coerceIn(0, dw - 1)
        val cropT = floor((0f - t.originY) / t.scaleY).toInt().coerceIn(0, dh - 1)
        val cropR = ceil((vw - t.originX) / t.scaleX).toInt().coerceIn(cropL + 1, dw)
        val cropB = ceil((vh - t.originY) / t.scaleY).toInt().coerceIn(cropT + 1, dh)

        return HwcViewportRect(
            cropL = cropL,
            cropT = cropT,
            cropR = cropR,
            cropB = cropB,
            scaleX = t.scaleX,
            scaleY = t.scaleY,
            posX = t.originX.roundToInt(),
            posY = t.originY.roundToInt(),
        )
    }

    /**
     * Returns true iff SurfaceView coordinate `(sx, sy)` falls inside the rendered desktop image
     * rectangle expanded by [edgeSlopPx] (in screen pixels). Returns false for non-finite inputs.
     */
    fun isInsideDesktop(
        sx: Float,
        sy: Float,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
        edgeSlopPx: Float = 0f,
    ): Boolean {
        if (!sx.isFinite() || !sy.isFinite()) return false
        val dw = desktopW.coerceAtLeast(1).toFloat()
        val dh = desktopH.coerceAtLeast(1).toFloat()
        val t = resolve(desktopW, desktopH, viewW, viewH, state)
        val slop = if (edgeSlopPx.isFinite()) edgeSlopPx.coerceAtLeast(0f) else 0f
        val minX = t.originX - slop
        val maxX = t.originX + dw * t.scaleX + slop
        val minY = t.originY - slop
        val maxY = t.originY + dh * t.scaleY + slop
        return sx in minX..maxX && sy in minY..maxY
    }

    /**
     * Maps a SurfaceView touch/pointer coordinate `(sx, sy)` into clamped desktop framebuffer pixels.
     */
    fun screenToDesktop(
        sx: Float,
        sy: Float,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
    ): Pair<Int, Int> {
        val dw = desktopW.coerceAtLeast(1)
        val dh = desktopH.coerceAtLeast(1)
        val t = resolve(dw, dh, viewW, viewH, state)
        val dx = ((sx - t.originX) / t.scaleX).roundToInt().coerceIn(0, dw - 1)
        val dy = ((sy - t.originY) / t.scaleY).roundToInt().coerceIn(0, dh - 1)
        return dx to dy
    }

    /**
     * Maps a desktop framebuffer pixel `(dx, dy)` onto its exact SurfaceView screen coordinate.
     */
    fun desktopToScreen(
        dx: Int,
        dy: Int,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
    ): Pair<Float, Float> {
        val t = resolve(desktopW, desktopH, viewW, viewH, state)
        val sx = t.originX + dx * t.scaleX
        val sy = t.originY + dy * t.scaleY
        return sx to sy
    }

    /**
     * Returns desktop pixels per physical screen pixel `(dxScale, dyScale)` for relative
     * Trackpad movement so `1.0x` sensitivity preserves consistent visual cursor speed across
     * `100%–200%` display scales and `1x–4x` viewport zoom levels.
     */
    fun desktopPixelsPerScreenPixel(
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
    ): Pair<Float, Float> {
        if (desktopW <= 0 || desktopH <= 0 || viewW <= 0 || viewH <= 0) return 1f to 1f
        val t = resolve(desktopW, desktopH, viewW, viewH, state)
        val dxScale = if (t.scaleX.isFinite() && t.scaleX > 0f) (1f / t.scaleX).coerceIn(0.125f, 2.5f) else 1f
        val dyScale = if (t.scaleY.isFinite() && t.scaleY > 0f) (1f / t.scaleY).coerceIn(0.125f, 2.5f) else 1f
        return dxScale to dyScale
    }

    /**
     * Applies a pinch-zoom step anchored at `(focusScreenX, focusScreenY)` while clamping pan
     * bounds so dead void outside the desktop image is never exposed.
     */
    fun applyPinchZoom(
        state: DesktopViewportState,
        scaleFactor: Float,
        focusScreenX: Float,
        focusScreenY: Float,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
    ): DesktopViewportState {
        if (!scaleFactor.isFinite() || scaleFactor <= 0f) return clampState(state, desktopW, desktopH, viewW, viewH)

        val oldT = resolve(desktopW, desktopH, viewW, viewH, state)
        val focusDx = (focusScreenX - oldT.originX) / oldT.scaleX
        val focusDy = (focusScreenY - oldT.originY) / oldT.scaleY

        val rawNewZoom = (oldT.clampedZoom * scaleFactor)
            .coerceIn(DesktopViewportState.MIN_ZOOM, DesktopViewportState.MAX_ZOOM)
        if (rawNewZoom <= DesktopViewportState.ZOOM_EPSILON && scaleFactor <= 1f) {
            return DesktopViewportState(
                zoom = DesktopViewportState.MIN_ZOOM,
                panX = 0f,
                panY = 0f,
                imeOffsetY = oldT.clampedImeOffsetY,
            )
        }

        val probeT = resolve(
            desktopW,
            desktopH,
            viewW,
            viewH,
            state.copy(zoom = rawNewZoom, panX = 0f, panY = 0f),
        )
        val desiredOriginX = focusScreenX - focusDx * probeT.scaleX
        val desiredOriginY = focusScreenY - focusDy * probeT.scaleY
        val desiredPanX = (desiredOriginX - probeT.centerOriginX).coerceIn(-probeT.maxPanX, probeT.maxPanX)
        val desiredPanY = (desiredOriginY - probeT.centerOriginY - probeT.clampedImeOffsetY)
            .coerceIn(-probeT.maxPanY, probeT.maxPanY)

        return DesktopViewportState(
            zoom = rawNewZoom,
            panX = desiredPanX,
            panY = desiredPanY,
            imeOffsetY = probeT.clampedImeOffsetY,
        )
    }

    /**
     * Translates the zoomed viewport by `(deltaScreenX, deltaScreenY)` screen pixels, clamped to
     * desktop edges.
     */
    fun applyPanDelta(
        state: DesktopViewportState,
        deltaScreenX: Float,
        deltaScreenY: Float,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
    ): DesktopViewportState {
        val next = state.copy(
            panX = state.panX + (if (deltaScreenX.isFinite()) deltaScreenX else 0f),
            panY = state.panY + (if (deltaScreenY.isFinite()) deltaScreenY else 0f),
        )
        return clampState(next, desktopW, desktopH, viewW, viewH)
    }

    /**
     * Computes a negative vertical push-up offset (`<= 0f`) when the desktop cursor would be
     * covered by the bottom [obscuredBottomPx] area (soft keyboard + extra-keys bar).
     */
    fun computeImePushUpOffset(
        cursorDesktopY: Int,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState = DesktopViewportState(),
        obscuredBottomPx: Float,
        marginPx: Float = 48f,
    ): Float {
        if (!obscuredBottomPx.isFinite() || obscuredBottomPx <= 0f || viewH <= 0) return 0f
        val safeMargin = marginPx.coerceAtLeast(0f)
        val unpushed = state.copy(imeOffsetY = 0f)
        val cursorScreenY = desktopToScreen(0, cursorDesktopY, desktopW, desktopH, viewW, viewH, unpushed).second
        val visibleBottomY = (viewH - obscuredBottomPx - safeMargin).coerceAtLeast(safeMargin)
        if (cursorScreenY <= visibleBottomY) return 0f
        val needed = visibleBottomY - cursorScreenY
        return needed.coerceIn(-(viewH * MAX_IME_PUSH_RATIO), 0f)
    }

    /**
     * Computes an automatic Edge-Pan screen delta when the Trackpad cursor approaches or crosses
     * the boundary of a zoomed (`zoom > 1.01x`) viewport.
     */
    fun computeEdgePanDelta(
        pointerDesktopX: Int,
        pointerDesktopY: Int,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
        state: DesktopViewportState,
        edgeThresholdPx: Float = 48f,
    ): Pair<Float, Float> {
        if (!state.isZoomed || viewW <= 0 || viewH <= 0) return 0f to 0f
        val edge = edgeThresholdPx.coerceIn(0f, minOf(viewW, viewH) * 0.45f)
        val (sx, sy) = desktopToScreen(pointerDesktopX, pointerDesktopY, desktopW, desktopH, viewW, viewH, state)

        val dx = when {
            sx < edge -> edge - sx
            sx > viewW - edge -> (viewW - edge) - sx
            else -> 0f
        }
        val dy = when {
            sy < edge -> edge - sy
            sy > viewH - edge -> (viewH - edge) - sy
            else -> 0f
        }
        if (dx == 0f && dy == 0f) return 0f to 0f

        val clamped = applyPanDelta(state, dx, dy, desktopW, desktopH, viewW, viewH)
        return (clamped.panX - state.panX) to (clamped.panY - state.panY)
    }

    fun clampState(
        state: DesktopViewportState,
        desktopW: Int,
        desktopH: Int,
        viewW: Int,
        viewH: Int,
    ): DesktopViewportState {
        val t = resolve(desktopW, desktopH, viewW, viewH, state)
        return DesktopViewportState(
            zoom = t.clampedZoom,
            panX = t.clampedPanX,
            panY = t.clampedPanY,
            imeOffsetY = t.clampedImeOffsetY,
        )
    }
}
