package io.github.beingnoability.aegisbox.ui.workspace

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Legacy discrete resolution presets kept for backward compatibility during incremental migration.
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

/**
 * Orthogonal desktop aspect ratio mode.
 *
 * `AUTO_FIT` locks the framebuffer to the exact physical aspect ratio of the host viewport (0 black
 * bars on 20:9 phones, tablets, and 4K external USB-C DP monitors). Fixed 16:9 modes render centered
 * letterboxed/pillarboxed via HWC `setCrop`/`setScale`/`setPosition`.
 */
enum class DesktopAspectMode(
    val id: String,
    val fixedWidth: Int? = null,
    val fixedHeight: Int? = null,
) {
    AUTO_FIT("auto"),
    FIXED_720P("720p", 1280, 720),
    FIXED_1080P("1080p", 1920, 1080),
    ;

    companion object {
        fun fromId(id: String?): DesktopAspectMode =
            entries.firstOrNull { it.id == id } ?: AUTO_FIT

        fun fromLegacyPresetId(id: String?): DesktopAspectMode = when (id) {
            "720p" -> FIXED_720P
            "1080p" -> FIXED_1080P
            else -> AUTO_FIT
        }
    }
}

/**
 * Orthogonal display scale applied in [DesktopAspectMode.AUTO_FIT] on phones/tablets.
 *
 * Dividing physical viewport dimensions by [scaleFactor] at a uniform 96 DPI / 24 px cursor baseline
 * preserves exact aspect ratio (0 black bars) and scales every widget, font, icon, titlebar, and
 * cursor strictly monotonically (`1.00x / 1.25x / 1.50x / 2.00x` -> effective `96 / 120 / 144 / 192`
 * screen-space DPI) with zero font-vs-panel mismatch and lower 3x AHardwareBuffer VRAM usage.
 */
enum class DesktopDisplayScale(
    val id: String,
    val scaleFactor: Float,
    val dpi: Int,
    val cursorSize: Int,
) {
    NATIVE_100("100", 1.00f, 96, 24),
    COMFORT_125("125", 1.25f, 96, 24),
    LARGE_150("150", 1.50f, 96, 24),
    XLARGE_200("200", 2.00f, 96, 24),
    ;

    companion object {
        val DEFAULT: DesktopDisplayScale = COMFORT_125

        fun fromId(id: String?): DesktopDisplayScale =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

data class DesktopResolution(
    val width: Int,
    val height: Int,
) {
    val aspectRatio: Float get() = width.toFloat() / height.coerceAtLeast(1).toFloat()
}

data class DesktopRenderTarget(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val cursorSize: Int,
) {
    val aspectRatio: Float get() = width.toFloat() / height.coerceAtLeast(1).toFloat()
    val totalPixels: Long get() = width.toLong() * height.toLong()
}

/**
 * Pure-Kotlin adaptive desktop resolution & swapchain stability policy (100% JVM unit-testable).
 *
 * Invariants:
 * 1. Always produces even-aligned (`% 2 == 0`) dimensions within `[640..3840] x [360..2560]`
 *    and within the 4K pixel budget (`width * height <= 8_300_000`).
 * 2. Preserves exact physical aspect ratio for [DesktopAspectMode.AUTO_FIT] across 20:9 phones,
 *    portrait phones, tablets, and native 1:1 4K USB-C DP monitors.
 * 3. Strictly ignores transient IME visibility height changes so opening the soft keyboard
 *    NEVER tears down or rebuilds the 3x `AHardwareBuffer` swapchain.
 */
object DesktopResolutionPolicy {
    const val MIN_WIDTH = 640
    const val MAX_WIDTH = 3840
    const val MIN_HEIGHT = 360
    const val MAX_HEIGHT = 2560
    const val MAX_TOTAL_PIXELS = 8_300_000L
    const val RECONFIGURE_DEBOUNCE_MS = 350L
    const val FULLSCREEN_SETTLE_DEBOUNCE_MS = 550L

    private const val LEGACY_MIN_HEIGHT = 480
    private const val LEGACY_MAX_WIDTH = 1920
    private const val LEGACY_MAX_HEIGHT = 1200
    private const val IME_WIDTH_STABILITY_TOLERANCE_PX = 64
    private const val ASPECT_CHANGE_THRESHOLD = 0.18
    private const val MIN_MEANINGFUL_WIDTH_DELTA_PX = 32
    private const val MIN_FULLSCREEN_HEIGHT_DELTA_PX = 24
    private const val STANDARD_DPI = 96
    private const val STANDARD_CURSOR_SIZE = 24

    /**
     * Computes the exact scaled framebuffer target, Xft DPI, and Xcursor size for the given
     * physical viewport, orthogonal [aspectMode] / [scale], and decoupled [canvasOrientation]
     * policy.
     *
     * When [isExternalDisplay] is true, [canvasOrientation], fixed aspect presets, and display
     * scale are ignored so external monitors always render native 1:1 (`MATCH_WINDOW` + `AUTO_FIT`
     * + `NATIVE_100`).
     */
    fun computeScaledResolution(
        viewWidthPx: Int,
        viewHeightPx: Int,
        aspectMode: DesktopAspectMode,
        scale: DesktopDisplayScale = DesktopDisplayScale.DEFAULT,
        isExternalDisplay: Boolean = false,
        canvasOrientation: DesktopCanvasOrientation = DesktopCanvasOrientation.MATCH_WINDOW,
        refDisplayLongPx: Int = 0,
        refDisplayShortPx: Int = 0,
    ): DesktopRenderTarget {
        val effectiveOrientation = if (isExternalDisplay) {
            DesktopCanvasOrientation.MATCH_WINDOW
        } else {
            canvasOrientation
        }

        if (!isExternalDisplay && aspectMode.fixedWidth != null && aspectMode.fixedHeight != null) {
            val swap = effectiveOrientation == DesktopCanvasOrientation.PORTRAIT
            val targetW = if (swap) aspectMode.fixedHeight else aspectMode.fixedWidth
            val targetH = if (swap) aspectMode.fixedWidth else aspectMode.fixedHeight
            return DesktopRenderTarget(
                width = evenFloorClamp(targetW, MIN_WIDTH, MAX_WIDTH),
                height = evenFloorClamp(targetH, MIN_HEIGHT, MAX_HEIGHT),
                dpi = STANDARD_DPI,
                cursorSize = STANDARD_CURSOR_SIZE,
            )
        }
        if (viewWidthPx <= 0 || viewHeightPx <= 0) {
            val swapFallback = effectiveOrientation == DesktopCanvasOrientation.PORTRAIT
            return DesktopRenderTarget(
                width = if (swapFallback) 720 else 1280,
                height = if (swapFallback) 1280 else 720,
                dpi = STANDARD_DPI,
                cursorSize = STANDARD_CURSOR_SIZE,
            )
        }

        val (effW, effH) = when (effectiveOrientation) {
            DesktopCanvasOrientation.MATCH_WINDOW -> viewWidthPx to viewHeightPx
            DesktopCanvasOrientation.LANDSCAPE, DesktopCanvasOrientation.PORTRAIT -> {
                val refLong = maxOf(refDisplayLongPx, refDisplayShortPx)
                val refShort = minOf(refDisplayLongPx, refDisplayShortPx)
                // Full-app portrait windowed mode subtracts TopBar + Segmented Toggle + BottomNav +
                // system bars (~30-35% of the long edge on 1080x1920..1116x2480 phones), leaving
                // ~64-72% of refLong. Split-screen / freeform windows drop to <= 50% (and
                // resolveReferenceDisplayBounds also zeros ref dims when Activity.isInMultiWindowMode).
                val useRef = refDisplayLongPx > 0 &&
                    refDisplayShortPx > 0 &&
                    maxOf(viewWidthPx, viewHeightPx) >= (refLong * 0.55).toInt()
                val (baseLong, baseShort) = if (useRef) {
                    refLong to refShort
                } else {
                    maxOf(viewWidthPx, viewHeightPx) to minOf(viewWidthPx, viewHeightPx)
                }
                if (effectiveOrientation == DesktopCanvasOrientation.LANDSCAPE) {
                    baseLong to baseShort
                } else {
                    baseShort to baseLong
                }
            }
        }

        val divisor = if (isExternalDisplay) 1.0 else scale.scaleFactor.toDouble().coerceAtLeast(1.0)
        val dpi = if (isExternalDisplay) STANDARD_DPI else scale.dpi
        val cursorSize = if (isExternalDisplay) STANDARD_CURSOR_SIZE else scale.cursorSize

        var w = effW.toDouble() / divisor
        var h = effH.toDouble() / divisor

        val dimDown = minOf(MAX_WIDTH / w, MAX_HEIGHT / h, 1.0)
        w *= dimDown
        h *= dimDown

        if (w * h > MAX_TOTAL_PIXELS.toDouble()) {
            val budgetDown = sqrt(MAX_TOTAL_PIXELS.toDouble() / (w * h))
            w *= budgetDown
            h *= budgetDown
        }

        if (w < MIN_WIDTH || h < MIN_HEIGHT) {
            val upScale = maxOf(MIN_WIDTH / w, MIN_HEIGHT / h)
            w *= upScale
            h *= upScale
        }

        var outW = evenNearestClamp(w, MIN_WIDTH, MAX_WIDTH)
        var outH = evenNearestClamp(h, MIN_HEIGHT, MAX_HEIGHT)

        if (outW.toLong() * outH.toLong() > MAX_TOTAL_PIXELS) {
            val guard = sqrt(MAX_TOTAL_PIXELS.toDouble() / (outW.toDouble() * outH.toDouble()))
            outW = evenFloorClamp((outW * guard).toInt(), MIN_WIDTH, MAX_WIDTH)
            outH = evenFloorClamp((outH * guard).toInt(), MIN_HEIGHT, MAX_HEIGHT)
        }

        return DesktopRenderTarget(width = outW, height = outH, dpi = dpi, cursorSize = cursorSize)
    }

    /**
     * Backward-compatible legacy adaptive resolution calculator (capped at 1920×1200).
     */
    fun computeAdaptiveSize(
        viewWidthPx: Int,
        viewHeightPx: Int,
        preset: DesktopResolutionPreset = DesktopResolutionPreset.AUTO_FIT,
    ): DesktopResolution {
        if (preset.fixedWidth != null && preset.fixedHeight != null) {
            return DesktopResolution(
                width = evenFloorClamp(preset.fixedWidth, MIN_WIDTH, LEGACY_MAX_WIDTH),
                height = evenFloorClamp(preset.fixedHeight, LEGACY_MIN_HEIGHT, LEGACY_MAX_HEIGHT),
            )
        }
        if (viewWidthPx <= 0 || viewHeightPx <= 0) {
            return DesktopResolution(1280, 720)
        }

        val rawW = viewWidthPx.toDouble()
        val rawH = viewHeightPx.toDouble()
        val downScale = minOf(LEGACY_MAX_WIDTH / rawW, LEGACY_MAX_HEIGHT / rawH, 1.0)
        var w = rawW * downScale
        var h = rawH * downScale

        if (w < MIN_WIDTH || h < LEGACY_MIN_HEIGHT) {
            val upScale = maxOf(MIN_WIDTH / w, LEGACY_MIN_HEIGHT / h)
            w *= upScale
            h *= upScale
        }

        return DesktopResolution(
            width = evenFloorClamp(w.roundToInt(), MIN_WIDTH, LEGACY_MAX_WIDTH),
            height = evenFloorClamp(h.roundToInt(), LEGACY_MIN_HEIGHT, LEGACY_MAX_HEIGHT),
        )
    }

    /**
     * Returns true ONLY when a viewport change warrants reconfiguring RandR / swapchain geometry
     * (orientation flip, cutout safe-area toggle, split-screen resize, or fullscreen toggle while
     * the soft keyboard is closed). Never reconfigures while [imeVisible] is true.
     */
    fun shouldReconfigureForViewportChange(
        prevViewW: Int,
        prevViewH: Int,
        newViewW: Int,
        newViewH: Int,
        aspectMode: DesktopAspectMode,
        scale: DesktopDisplayScale = DesktopDisplayScale.DEFAULT,
        isExternalDisplay: Boolean = false,
        imeVisible: Boolean = false,
        canvasOrientation: DesktopCanvasOrientation = DesktopCanvasOrientation.MATCH_WINDOW,
        refDisplayLongPx: Int = 0,
        refDisplayShortPx: Int = 0,
    ): Boolean {
        if (!isExternalDisplay && aspectMode != DesktopAspectMode.AUTO_FIT) return false
        if (imeVisible) return false
        if (newViewW <= 0 || newViewH <= 0) return false
        if (prevViewW <= 0 || prevViewH <= 0) return true

        val dw = abs(newViewW - prevViewW)
        val dh = abs(newViewH - prevViewH)
        if (dw < MIN_MEANINGFUL_WIDTH_DELTA_PX && dh < MIN_FULLSCREEN_HEIGHT_DELTA_PX) {
            return false
        }

        val prevTarget = computeScaledResolution(
            prevViewW, prevViewH, aspectMode, scale, isExternalDisplay,
            canvasOrientation, refDisplayLongPx, refDisplayShortPx,
        )
        val newTarget = computeScaledResolution(
            newViewW, newViewH, aspectMode, scale, isExternalDisplay,
            canvasOrientation, refDisplayLongPx, refDisplayShortPx,
        )
        return prevTarget.width != newTarget.width || prevTarget.height != newTarget.height
    }

    /**
     * Selects the settle debounce window for a viewport reconfiguration. Fullscreen transitions
     * and same-width height-only inset changes (status bar / gesture pill hide animations) use a
     * longer settle window so multi-step bar animations coalesce into a single RandR resize.
     */
    fun reconfigureDebounceMs(
        prevViewW: Int,
        prevViewH: Int,
        newViewW: Int,
        newViewH: Int,
        fullscreenTransitionActive: Boolean = false,
    ): Long =
        if (fullscreenTransitionActive || (
                prevViewW > 0 && prevViewH > 0 &&
                    abs(newViewW - prevViewW) < MIN_MEANINGFUL_WIDTH_DELTA_PX &&
                    abs(newViewH - prevViewH) >= MIN_FULLSCREEN_HEIGHT_DELTA_PX
                )
        ) {
            FULLSCREEN_SETTLE_DEBOUNCE_MS
        } else {
            RECONFIGURE_DEBOUNCE_MS
        }

    /**
     * Backward-compatible legacy viewport change check. Ignores width-stable vertical deltas
     * (such as transient IME shrink/expand) and non-`AUTO_FIT` presets.
     */
    fun shouldReconfigureForViewportChange(
        prevViewW: Int,
        prevViewH: Int,
        newViewW: Int,
        newViewH: Int,
        preset: DesktopResolutionPreset,
        imeVisible: Boolean = false,
    ): Boolean {
        if (preset != DesktopResolutionPreset.AUTO_FIT) return false
        if (imeVisible) return false
        if (newViewW <= 0 || newViewH <= 0) return false
        if (prevViewW <= 0 || prevViewH <= 0) return true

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

    private fun evenNearestClamp(value: Double, min: Int, max: Int): Int {
        val roundedEven = ((value / 2.0).roundToInt() * 2)
        return roundedEven.coerceIn(min, max) and 0xFFFE
    }

    private fun evenFloorClamp(value: Int, min: Int, max: Int): Int =
        value.coerceIn(min, max) and 0xFFFE
}
