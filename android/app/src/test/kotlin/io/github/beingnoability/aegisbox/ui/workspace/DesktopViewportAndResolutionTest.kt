package io.github.beingnoability.aegisbox.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DesktopViewportAndResolutionTest {

    /* ==================== DesktopResolutionPolicy Orthogonal Scaling Tests ==================== */

    @Test
    fun redMagic20By9ScalesPreserveExactAspectAcrossAllDisplayScales() {
        val t100 = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.NATIVE_100,
        )
        assertEquals(DesktopRenderTarget(2480, 1116, dpi = 96, cursorSize = 24), t100)

        val t125 = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
        )
        assertEquals(DesktopRenderTarget(1984, 892, dpi = 96, cursorSize = 24), t125)

        val t150 = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.LARGE_150,
        )
        assertEquals(DesktopRenderTarget(1654, 744, dpi = 96, cursorSize = 24), t150)

        val t200 = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.XLARGE_200,
        )
        assertEquals(DesktopRenderTarget(1240, 558, dpi = 96, cursorSize = 24), t200)

        // Effective screen-space DPI (`scaleFactor * dpi`) must be strictly monotonic (96 < 120 < 144 < 192)
        val effDpis = DesktopDisplayScale.entries.map { it.scaleFactor * it.dpi }
        for (i in 1 until effDpis.size) {
            assertTrue("Effective DPI must strictly increase: $effDpis", effDpis[i] > effDpis[i - 1])
        }

        val nativeAspect = 2480f / 1116f
        for (target in listOf(t100, t125, t150, t200)) {
            assertEquals(0, target.width % 2)
            assertEquals(0, target.height % 2)
            assertTrue(target.totalPixels <= DesktopResolutionPolicy.MAX_TOTAL_PIXELS)
            assertEquals(nativeAspect, target.aspectRatio, 0.005f)
        }
    }

    @Test
    fun externalDisplaySupportsNative4kAndEnforcesPixelBudget() {
        val uhd4k = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 3840,
            viewHeightPx = 2160,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.XLARGE_200, // ignored on external display
            isExternalDisplay = true,
        )
        assertEquals(DesktopRenderTarget(3840, 2160, dpi = 96, cursorSize = 24), uhd4k)
        assertTrue(uhd4k.totalPixels <= DesktopResolutionPolicy.MAX_TOTAL_PIXELS)

        val fiveK = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 5120,
            viewHeightPx = 2880,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            isExternalDisplay = true,
        )
        assertEquals(DesktopRenderTarget(3840, 2160, dpi = 96, cursorSize = 24), fiveK)

        // 3840x2400 = 9.216MP exceeds 8.3MP budget -> scaled proportionally within budget
        val uhd16by10 = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 3840,
            viewHeightPx = 2400,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.NATIVE_100,
            isExternalDisplay = true,
        )
        assertTrue("Expected <= 8.3MP, got ${uhd16by10.totalPixels}", uhd16by10.totalPixels <= DesktopResolutionPolicy.MAX_TOTAL_PIXELS)
        assertEquals(0, uhd16by10.width % 2)
        assertEquals(0, uhd16by10.height % 2)
        assertEquals(3840f / 2400f, uhd16by10.aspectRatio, 0.01f)

        // Extreme portrait 1440x3200 clamps cleanly to MAX_HEIGHT=2560 preserving aspect
        val tallPhone = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1440,
            viewHeightPx = 3200,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.NATIVE_100,
        )
        assertEquals(1152, tallPhone.width)
        assertEquals(2560, tallPhone.height)
    }

    @Test
    fun fixedAspectModesAndStringSerializationWorkCleanly() {
        assertEquals(
            DesktopRenderTarget(1280, 720, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(2480, 1116, DesktopAspectMode.FIXED_720P, DesktopDisplayScale.NATIVE_100),
        )
        assertEquals(
            DesktopRenderTarget(1920, 1080, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(1116, 2480, DesktopAspectMode.FIXED_1080P, DesktopDisplayScale.XLARGE_200),
        )
        assertEquals(DesktopAspectMode.AUTO_FIT, DesktopAspectMode.fromId("auto"))
        assertEquals(DesktopAspectMode.FIXED_720P, DesktopAspectMode.fromId("720p"))
        assertEquals(DesktopAspectMode.FIXED_1080P, DesktopAspectMode.fromId("1080p"))
        assertEquals(DesktopAspectMode.AUTO_FIT, DesktopAspectMode.fromId("invalid"))

        assertEquals(DesktopDisplayScale.COMFORT_125, DesktopDisplayScale.DEFAULT)
        assertEquals(DesktopDisplayScale.NATIVE_100, DesktopDisplayScale.fromId("100"))
        assertEquals(DesktopDisplayScale.LARGE_150, DesktopDisplayScale.fromId("150"))
        assertEquals(DesktopDisplayScale.DEFAULT, DesktopDisplayScale.fromId(null))
    }

    @Test
    fun viewportReconfigureRespectsImeVisibilityFullscreenAndCutoutSafeArea() {
        // IME open in portrait or landscape -> NEVER reconfigure
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2480,
                newViewW = 1116,
                newViewH = 1320,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = true,
            ),
        )
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 2480,
                prevViewH = 1116,
                newViewW = 2480,
                newViewH = 540,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = true,
            ),
        )

        // Entering portrait fullscreen (IME closed, height jumps +700px) -> MUST reconfigure
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 1780,
                newViewW = 1116,
                newViewH = 2480,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )

        // Toggling cutout safe-area on landscape phone (2480 -> 2360) -> MUST reconfigure
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 2480,
                prevViewH = 1116,
                newViewW = 2360,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )

        // Orientation flip portrait -> landscape -> MUST reconfigure
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2480,
                newViewW = 2480,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )

        // Gesture-pill 48px and threshold 24px vertical inset deltas (IME closed) -> MUST reconfigure
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2432,
                newViewW = 1116,
                newViewH = 2480,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2456,
                newViewW = 1116,
                newViewH = 2480,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )
        // Strict IME gating still blocks 48px height delta when soft keyboard is visible
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2432,
                newViewW = 1116,
                newViewH = 2480,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = true,
            ),
        )

        // Sub-24px vertical jitter -> ignored
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2457,
                newViewW = 1116,
                newViewH = 2480,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )

        // Tiny sub-threshold jitter -> ignored
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 2480,
                prevViewH = 1116,
                newViewW = 2472,
                newViewH = 1112,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                imeVisible = false,
            ),
        )

        // Settle debounce selects longer window for fullscreen & same-width height transitions
        assertEquals(
            DesktopResolutionPolicy.FULLSCREEN_SETTLE_DEBOUNCE_MS,
            DesktopResolutionPolicy.reconfigureDebounceMs(1056, 1760, 1116, 2320, fullscreenTransitionActive = true),
        )
        assertEquals(
            DesktopResolutionPolicy.FULLSCREEN_SETTLE_DEBOUNCE_MS,
            DesktopResolutionPolicy.reconfigureDebounceMs(1116, 2432, 1116, 2480, fullscreenTransitionActive = false),
        )
        assertEquals(
            DesktopResolutionPolicy.RECONFIGURE_DEBOUNCE_MS,
            DesktopResolutionPolicy.reconfigureDebounceMs(1116, 2480, 2480, 1116, fullscreenTransitionActive = false),
        )

        // Fixed aspect modes NEVER reconfigure on viewport resize
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 2480,
                newViewW = 2480,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.FIXED_1080P,
                imeVisible = false,
            ),
        )
    }

    /* ==================== ViewportTransform HWC & Coordinate Math Tests ==================== */

    @Test
    fun hwcViewportProducesZeroLetterboxOnMatchedAspectAndCenteredLetterboxOn16By9() {
        // Exact 20:9 scaled desktop (1984x892) inside 2480x1116 -> edge-to-edge zero bars
        val matched = ViewportTransform.computeHwcViewport(
            desktopW = 1984,
            desktopH = 892,
            viewW = 2480,
            viewH = 1116,
            state = DesktopViewportState(),
        )
        assertEquals(0, matched.cropL)
        assertEquals(0, matched.cropT)
        assertEquals(1984, matched.cropR)
        assertEquals(892, matched.cropB)
        assertEquals(0, matched.posX)
        assertEquals(0, matched.posY)
        assertEquals(2480f / 1984f, matched.scaleX, 0.0001f)
        assertEquals(1116f / 892f, matched.scaleY, 0.0001f)

        // Fixed 16:9 (1920x1080) inside 20:9 (2480x1116) -> centered pillarbox (248px each side)
        val letterboxed = ViewportTransform.computeHwcViewport(
            desktopW = 1920,
            desktopH = 1080,
            viewW = 2480,
            viewH = 1116,
            state = DesktopViewportState(),
        )
        assertEquals(0, letterboxed.cropL)
        assertEquals(0, letterboxed.cropT)
        assertEquals(1920, letterboxed.cropR)
        assertEquals(1080, letterboxed.cropB)
        assertEquals(248, letterboxed.posX)
        assertEquals(0, letterboxed.posY)
        assertEquals(1116f / 1080f, letterboxed.scaleX, 0.0001f)
        assertEquals(letterboxed.scaleX, letterboxed.scaleY, 0.0001f)
    }

    @Test
    fun screenToDesktopAndDesktopToScreenRoundtripAccuratelyAcrossTransforms() {
        val configs = listOf(
            // Native 20:9 @ 1.0x
            Triple(1984 to 892, 2480 to 1116, DesktopViewportState(zoom = 1.0f)),
            // Zoomed 2.5x + panned
            Triple(1984 to 892, 2480 to 1116, DesktopViewportState(zoom = 2.5f, panX = 420f, panY = -210f)),
            // Letterboxed 16:9 on 20:9 @ 1.0x
            Triple(1920 to 1080, 2480 to 1116, DesktopViewportState(zoom = 1.0f)),
            // Letterboxed 16:9 on 20:9 @ 2.5x + panned + IME pushed up
            Triple(1920 to 1080, 2480 to 1116, DesktopViewportState(zoom = 2.5f, panX = -300f, panY = 180f, imeOffsetY = -260f)),
        )

        for ((desk, view, st) in configs) {
            val (dw, dh) = desk
            val (vw, vh) = view
            val samples = listOf(0 to 0, dw / 2 to dh / 2, dw - 1 to dh - 1, 317 to 491, dw - 120 to 85)
            for ((dx, dy) in samples) {
                val (sx, sy) = ViewportTransform.desktopToScreen(dx, dy, dw, dh, vw, vh, st)
                val (rx, ry) = ViewportTransform.screenToDesktop(sx, sy, dw, dh, vw, vh, st)
                assertEquals("X roundtrip mismatch for ($dx,$dy) under $st", dx, rx)
                assertEquals("Y roundtrip mismatch for ($dx,$dy) under $st", dy, ry)
            }
        }
    }

    @Test
    fun pinchZoomAnchorsFocalPointAndClampsPanWithoutExposingDeadVoid() {
        val dw = 2000
        val dh = 1000
        val vw = 2000
        val vh = 1000
        val focusX = 650f
        val focusY = 380f

        val before = DesktopViewportState(zoom = 1.0f)
        val (deskFocusX, deskFocusY) = ViewportTransform.screenToDesktop(focusX, focusY, dw, dh, vw, vh, before)

        val zoomed = ViewportTransform.applyPinchZoom(
            state = before,
            scaleFactor = 2.0f,
            focusScreenX = focusX,
            focusScreenY = focusY,
            desktopW = dw,
            desktopH = dh,
            viewW = vw,
            viewH = vh,
        )
        assertEquals(2.0f, zoomed.zoom, 0.001f)
        val (afterSx, afterSy) = ViewportTransform.desktopToScreen(deskFocusX, deskFocusY, dw, dh, vw, vh, zoomed)
        assertEquals("Focal X must stay anchored under pinch", focusX, afterSx, 1.5f)
        assertEquals("Focal Y must stay anchored under pinch", focusY, afterSy, 1.5f)

        // Massive pan attempt must clamp cleanly to edge (no dead void!)
        val overPanned = ViewportTransform.applyPanDelta(zoomed, 99_999f, -99_999f, dw, dh, vw, vh)
        val rect = ViewportTransform.computeHwcViewport(dw, dh, vw, vh, overPanned)
        assertTrue("Left edge cannot move past 0 (posX=${rect.posX})", rect.posX <= 0)
        val rightEdge = rect.posX + dw * rect.scaleX
        assertTrue("Right edge cannot leave void (rightEdge=$rightEdge < $vw)", rightEdge >= vw - 1f)
        val bottomEdge = rect.posY + dh * rect.scaleY
        assertTrue("Bottom edge cannot leave void (bottomEdge=$bottomEdge < $vh)", bottomEdge >= vh - 1f)

        // Zoom ceiling clamped at 4.0x; zooming back down snaps cleanly to 1.0x / pan (0, 0)
        val maxed = ViewportTransform.applyPinchZoom(zoomed, 10.0f, focusX, focusY, dw, dh, vw, vh)
        assertEquals(DesktopViewportState.MAX_ZOOM, maxed.zoom, 0.001f)
        val reset = ViewportTransform.applyPinchZoom(maxed, 0.1f, focusX, focusY, dw, dh, vw, vh)
        assertEquals(1.0f, reset.zoom, 0.001f)
        assertEquals(0f, reset.panX, 0.001f)
        assertEquals(0f, reset.panY, 0.001f)
    }

    @Test
    fun imePushUpMovesCoveredCursorAboveKeyboardAndIgnoresVisibleCursor() {
        val dw = 1984
        val dh = 892
        val vw = 2480
        val vh = 1116
        val obscured = 520f // IME + extra-keys bar covering bottom 520px
        val margin = 48f

        // Cursor near top (y=120 -> screenY ~150) is well above visibleBottom (548) -> 0 push-up
        val topOffset = ViewportTransform.computeImePushUpOffset(
            cursorDesktopY = 120,
            desktopW = dw,
            desktopH = dh,
            viewW = vw,
            viewH = vh,
            obscuredBottomPx = obscured,
            marginPx = margin,
        )
        assertEquals(0f, topOffset, 0.001f)

        // Cursor near bottom (y=840 -> screenY ~1051) is covered -> pushed up to 1116 - 520 - 48 = 548
        val bottomOffset = ViewportTransform.computeImePushUpOffset(
            cursorDesktopY = 840,
            desktopW = dw,
            desktopH = dh,
            viewW = vw,
            viewH = vh,
            obscuredBottomPx = obscured,
            marginPx = margin,
        )
        assertTrue("Expected negative push-up offset, got $bottomOffset", bottomOffset < -400f)
        val shiftedState = DesktopViewportState(imeOffsetY = bottomOffset)
        val (_, newScreenY) = ViewportTransform.desktopToScreen(0, 840, dw, dh, vw, vh, shiftedState)
        assertEquals(vh - obscured - margin, newScreenY, 1.5f)
    }

    @Test
    fun edgePanActivatesNearZoomedBoundaryAndStopsAtDesktopEdge() {
        val dw = 2000
        val dh = 1000
        val vw = 2000
        val vh = 1000

        // Unzoomed 1.0x -> Edge-Pan must stay 0
        assertEquals(
            0f to 0f,
            ViewportTransform.computeEdgePanDelta(1990, 500, dw, dh, vw, vh, DesktopViewportState(zoom = 1.0f)),
        )

        // Zoomed 2.0x centered -> visible desktop X is [500..1500]. Moving cursor to 1490 puts sx=1980 (> 1952)
        val zoomed = DesktopViewportState(zoom = 2.0f)
        val (dx, dy) = ViewportTransform.computeEdgePanDelta(1490, 500, dw, dh, vw, vh, zoomed, edgeThresholdPx = 48f)
        assertTrue("Expected negative panX to reveal right content, got $dx", dx < 0f)
        assertEquals(0f, dy, 0.001f)

        // Apply edge-pan and verify cursor moved inside safe margin
        val panned = ViewportTransform.applyPanDelta(zoomed, dx, dy, dw, dh, vw, vh)
        val (newSx, _) = ViewportTransform.desktopToScreen(1490, 500, dw, dh, vw, vh, panned)
        assertTrue("Cursor should now sit inside right edge threshold (sx=$newSx)", abs(newSx - (vw - 48f)) < 2f)

        // Already at hard right edge -> further edge-pan delta clamps to 0
        val atRightEdge = ViewportTransform.applyPanDelta(zoomed, -10_000f, 0f, dw, dh, vw, vh)
        val (edgeDx, _) = ViewportTransform.computeEdgePanDelta(1995, 500, dw, dh, vw, vh, atRightEdge)
        assertEquals(0f, edgeDx, 0.001f)
    }

    /* ==================== Decoupled Canvas Orientation (Shape A) Tests ==================== */

    @Test
    fun canvasOrientationLandscapePortraitAndMatchWindowWithPhysicalRef() {
        // Physical phone display 1116x2480 @ 125% scale: LANDSCAPE canvas produces identical 1984x892
        // in BOTH windowed portrait (1116x1860) and fullscreen landscape (2480x1116) -> 0 RandR resizes!
        val windowedLand = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1116,
            viewHeightPx = 1860,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        val fullscreenLand = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(1984, 892, dpi = 96, cursorSize = 24), windowedLand)
        assertEquals(windowedLand, fullscreenLand)
        assertFalse(
            "Toggling windowed portrait <-> fullscreen landscape with LANDSCAPE canvas must trigger 0 RandR resizes",
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 1860,
                newViewW = 2480,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )

        // PORTRAIT canvas swaps ref axes -> identical 892x1984 in both windowed & fullscreen
        val windowedPort = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1116,
            viewHeightPx = 1860,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        val fullscreenPort = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 2480,
            viewHeightPx = 1116,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(892, 1984, dpi = 96, cursorSize = 24), windowedPort)
        assertEquals(windowedPort, fullscreenPort)
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 1860,
                newViewW = 2480,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )

        // MATCH_WINDOW ignores physical ref and follows live SurfaceView geometry
        val matchWin = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1116,
            viewHeightPx = 1860,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.MATCH_WINDOW,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(892, 1488, dpi = 96, cursorSize = 24), matchWin)
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1116,
                prevViewH = 1860,
                newViewW = 2480,
                newViewH = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                canvasOrientation = DesktopCanvasOrientation.MATCH_WINDOW,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )
    }

    @Test
    fun windowedPortraitWithAppChromeUsesRefDisplayWhileSplitScreenFallsBack() {
        // Real portrait windowed phone SurfaceView loses ~29-36% of long edge to TopBar +
        // Terminal/Desktop toggle + BottomNav + system bars (e.g., 1028x1708 on 1080x2400 AVD,
        // 1068x1760 on 1116x2480 RedMagic 8S Pro) -> MUST still use ref display for 0-RandR fullscreen!
        val avdWindowed = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1028,
            viewHeightPx = 1708,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            refDisplayLongPx = 2400,
            refDisplayShortPx = 1080,
        )
        assertEquals(DesktopRenderTarget(1920, 864, dpi = 96, cursorSize = 24), avdWindowed)
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1028,
                prevViewH = 1708,
                newViewW = 2400,
                newViewH = 1080,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
                refDisplayLongPx = 2400,
                refDisplayShortPx = 1080,
            ),
        )

        val phoneWindowed = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1068,
            viewHeightPx = 1760,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(1984, 892, dpi = 96, cursorSize = 24), phoneWindowed)

        // Split-screen 1116x1200 has max side 1200 < 0.55 * 2480 (1364) -> uses view dims (1200, 1116)
        val splitLand = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1116,
            viewHeightPx = 1200,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(960, 892, dpi = 96, cursorSize = 24), splitLand)

        val splitPort = DesktopResolutionPolicy.computeScaledResolution(
            viewWidthPx = 1116,
            viewHeightPx = 1200,
            aspectMode = DesktopAspectMode.AUTO_FIT,
            scale = DesktopDisplayScale.COMFORT_125,
            canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            refDisplayLongPx = 2480,
            refDisplayShortPx = 1116,
        )
        assertEquals(DesktopRenderTarget(892, 960, dpi = 96, cursorSize = 24), splitPort)

        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1068,
                prevViewH = 1760,
                newViewW = 1116,
                newViewH = 1200,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )
    }

    @Test
    fun portraitFixedPresetsSwapAndExternalDisplayIgnoresCanvasOrientation() {
        assertEquals(
            DesktopRenderTarget(720, 1280, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 1116,
                viewHeightPx = 1860,
                aspectMode = DesktopAspectMode.FIXED_720P,
                canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            ),
        )
        assertEquals(
            DesktopRenderTarget(1080, 1920, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 1116,
                viewHeightPx = 1860,
                aspectMode = DesktopAspectMode.FIXED_1080P,
                canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            ),
        )
        assertEquals(
            DesktopRenderTarget(1280, 720, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 1116,
                viewHeightPx = 1860,
                aspectMode = DesktopAspectMode.FIXED_720P,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
            ),
        )
        // Zero-view fallback respects PORTRAIT canvas orientation
        assertEquals(
            DesktopRenderTarget(720, 1280, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 0,
                viewHeightPx = 0,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
            ),
        )

        // External USB-C DP ignores canvasOrientation, fixed preset, scale, and phone ref dims
        assertEquals(
            DesktopRenderTarget(3840, 2160, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 3840,
                viewHeightPx = 2160,
                aspectMode = DesktopAspectMode.FIXED_720P,
                scale = DesktopDisplayScale.XLARGE_200,
                isExternalDisplay = true,
                canvasOrientation = DesktopCanvasOrientation.PORTRAIT,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )
        assertEquals(
            DesktopRenderTarget(1080, 1920, dpi = 96, cursorSize = 24),
            DesktopResolutionPolicy.computeScaledResolution(
                viewWidthPx = 1080,
                viewHeightPx = 1920,
                aspectMode = DesktopAspectMode.AUTO_FIT,
                scale = DesktopDisplayScale.COMFORT_125,
                isExternalDisplay = true,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
            ),
        )
    }

    @Test
    fun isInsideDesktopAndLandscapeInPortraitWindowHwcImeZoomMath() {
        val dw = 1984
        val dh = 892
        val vw = 1050
        val vh = 1850

        // 1984x892 centered in 1050x1850 portrait container: scale = 1050/1984, Y in [688.96 .. 1161.04]
        val hwc = ViewportTransform.computeHwcViewport(dw, dh, vw, vh)
        assertEquals(0, hwc.cropL)
        assertEquals(0, hwc.cropT)
        assertEquals(dw, hwc.cropR)
        assertEquals(dh, hwc.cropB)
        assertEquals(0, hwc.posX)
        assertEquals(689, hwc.posY)
        assertEquals(1050f / 1984f, hwc.scaleX, 0.0001f)
        assertEquals(hwc.scaleX, hwc.scaleY, 0.0001f)

        // isInsideDesktop boundary, dark margin, edgeSlopPx halo, and non-finite guards
        assertTrue(ViewportTransform.isInsideDesktop(525f, 925f, dw, dh, vw, vh))
        assertFalse(ViewportTransform.isInsideDesktop(525f, 200f, dw, dh, vw, vh))
        assertFalse(ViewportTransform.isInsideDesktop(525f, 1600f, dw, dh, vw, vh))
        assertFalse(ViewportTransform.isInsideDesktop(525f, 675f, dw, dh, vw, vh, edgeSlopPx = 0f))
        assertTrue(ViewportTransform.isInsideDesktop(525f, 675f, dw, dh, vw, vh, edgeSlopPx = 24f))
        assertTrue(ViewportTransform.isInsideDesktop(525f, 1175f, dw, dh, vw, vh, edgeSlopPx = 24f))
        assertFalse(ViewportTransform.isInsideDesktop(Float.NaN, 925f, dw, dh, vw, vh))
        assertFalse(ViewportTransform.isInsideDesktop(525f, Float.POSITIVE_INFINITY, dw, dh, vw, vh))

        // IME covering bottom 760px pushes covered bottom cursor (dy=850) up to visibleBottom (1042px)
        val imeOffset = ViewportTransform.computeImePushUpOffset(
            cursorDesktopY = 850,
            desktopW = dw,
            desktopH = dh,
            viewW = vw,
            viewH = vh,
            obscuredBottomPx = 760f,
            marginPx = 48f,
        )
        assertTrue("Expected negative IME push-up offset, got $imeOffset", imeOffset < -80f)
        val shifted = DesktopViewportState(imeOffsetY = imeOffset)
        val (_, shiftedY) = ViewportTransform.desktopToScreen(0, 850, dw, dh, vw, vh, shifted)
        assertEquals(1850f - 760f - 48f, shiftedY, 1.5f)
        assertTrue(ViewportTransform.isInsideDesktop(525f, 600f, dw, dh, vw, vh, shifted))
        assertFalse(ViewportTransform.isInsideDesktop(525f, 1150f, dw, dh, vw, vh, shifted))

        // Pinch zoom 2.5x expands horizontally past 1050 (pannable X) while keeping vertical centered (panY == 0)
        val zoomed = ViewportTransform.applyPinchZoom(
            state = DesktopViewportState(),
            scaleFactor = 2.5f,
            focusScreenX = 525f,
            focusScreenY = 925f,
            desktopW = dw,
            desktopH = dh,
            viewW = vw,
            viewH = vh,
        )
        assertEquals(2.5f, zoomed.zoom, 0.001f)
        val panned = ViewportTransform.applyPanDelta(zoomed, 500f, 500f, dw, dh, vw, vh)
        assertEquals(500f, panned.panX, 0.5f)
        assertEquals(0f, panned.panY, 0.001f)
        val zoomedHwc = ViewportTransform.computeHwcViewport(dw, dh, vw, vh, panned)
        assertTrue("Zoomed cropL must be > 0 (got ${zoomedHwc.cropL})", zoomedHwc.cropL > 0)
        assertTrue("Zoomed cropR must be < $dw (got ${zoomedHwc.cropR})", zoomedHwc.cropR < dw)
        assertEquals(0, zoomedHwc.cropT)
        assertEquals(dh, zoomedHwc.cropB)
        assertEquals(335, zoomedHwc.posY)
    }
}
