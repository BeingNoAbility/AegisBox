package io.github.beingnoability.aegisbox.ui.workspace

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Discrete resolution presets for AegisBox's adaptive zero-copy desktop swapchain.
 */
enum class DesktopResolutionPreset(
    val id: String,
    val label: String,
    val fixedWidth: Int? = null,
    val fixedHeight: Int? = null,
) {
    AUTO_FIT("auto", "Auto Fit"),
    HD_720P("720p", "720p (1280×720)", 1280, 720),
    HD_900P("900p", "900p (1600×900)", 1600, 900),
    FHD_1080P("1080p", "1080p (1920×1080)", 1920, 1080),
    ;

    companion object {
        fun fromId(id: String): DesktopResolutionPreset =
            entries.firstOrNull { it.id == id } ?: AUTO_FIT
    }
}

data class DesktopResolution(
    val width: Int,
    val height: Int,
) {
    val aspectRatio: Float get() = width.toFloat() / height.coerceAtLeast(1).toFloat()
}

/**
 * Pure-Kotlin adaptive desktop resolution & swapchain stability policy (100% JVM unit-testable).
 *
 * Invariants:
 * 1. Always produces even-aligned (`% 2 == 0`) dimensions clamped to `[640..1920] x [480..1200]`.
 * 2. Preserves viewport orientation/aspect ratio for `AUTO_FIT` across portrait phones, landscape
 *    phones, tablets, and external USB-C DP monitors.
 * 3. Strictly ignores transient IME height shrink/restore deltas so opening the soft keyboard
 *    NEVER tears down or rebuilds the 3x `AHardwareBuffer` swapchain.
 */
object DesktopResolutionPolicy {
    const val MIN_WIDTH = 640
    const val MAX_WIDTH = 1920
    const val MIN_HEIGHT = 480
    const val MAX_HEIGHT = 1200
    const val RECONFIGURE_DEBOUNCE_MS = 350L

    private const val IME_WIDTH_STABILITY_TOLERANCE_PX = 64
    private const val ASPECT_CHANGE_THRESHOLD = 0.18

    fun computeAdaptiveSize(
        viewWidthPx: Int,
        viewHeightPx: Int,
        preset: DesktopResolutionPreset = DesktopResolutionPreset.AUTO_FIT,
    ): DesktopResolution {
        if (preset.fixedWidth != null && preset.fixedHeight != null) {
            return DesktopResolution(
                width = evenClamp(preset.fixedWidth, MIN_WIDTH, MAX_WIDTH),
                height = evenClamp(preset.fixedHeight, MIN_HEIGHT, MAX_HEIGHT),
            )
        }
        if (viewWidthPx <= 0 || viewHeightPx <= 0) {
            return DesktopResolution(1280, 720)
        }

        val rawW = viewWidthPx.toDouble()
        val rawH = viewHeightPx.toDouble()
        val downScale = minOf(MAX_WIDTH / rawW, MAX_HEIGHT / rawH, 1.0)
        var w = rawW * downScale
        var h = rawH * downScale

        if (w < MIN_WIDTH || h < MIN_HEIGHT) {
            val upScale = maxOf(MIN_WIDTH / w, MIN_HEIGHT / h)
            w *= upScale
            h *= upScale
        }

        return DesktopResolution(
            width = evenClamp(w.roundToInt(), MIN_WIDTH, MAX_WIDTH),
            height = evenClamp(h.roundToInt(), MIN_HEIGHT, MAX_HEIGHT),
        )
    }

    /**
     * Returns true ONLY when a viewport geometry change represents a genuine orientation flip
     * or major window/split-screen width resize (NEVER a transient vertical IME shrink/expand).
     */
    fun shouldReconfigureForViewportChange(
        prevViewW: Int,
        prevViewH: Int,
        newViewW: Int,
        newViewH: Int,
        preset: DesktopResolutionPreset,
    ): Boolean {
        if (preset != DesktopResolutionPreset.AUTO_FIT) return false
        if (newViewW <= 0 || newViewH <= 0) return false
        if (prevViewW <= 0 || prevViewH <= 0) return true

        // Opening/closing the Android IME or toggling system bars changes height while width stays
        // unchanged (even if height temporarily drops below width in portrait). Never rebuild AHB!
        if (abs(newViewW - prevViewW) <= IME_WIDTH_STABILITY_TOLERANCE_PX) return false

        val prevLandscape = prevViewW >= prevViewH
        val newLandscape = newViewW >= newViewH
        val prevAspect = prevViewW.toDouble() / prevViewH.toDouble()
        val newAspect = newViewW.toDouble() / newViewH.toDouble()
        val aspectDelta = abs(newAspect - prevAspect) / prevAspect.coerceAtLeast(0.01)

        if (!((prevLandscape != newLandscape) || aspectDelta >= ASPECT_CHANGE_THRESHOLD)) {
            return false
        }

        val prevSize = computeAdaptiveSize(prevViewW, prevViewH, preset)
        val newSize = computeAdaptiveSize(newViewW, newViewH, preset)
        return prevSize != newSize
    }

    private fun evenClamp(value: Int, min: Int, max: Int): Int =
        value.coerceIn(min, max) and 0xFFFE
}
