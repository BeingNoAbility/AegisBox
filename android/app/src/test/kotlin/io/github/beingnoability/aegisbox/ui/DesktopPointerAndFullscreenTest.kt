package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import io.github.beingnoability.aegisbox.core.BackupManifestDto
import io.github.beingnoability.aegisbox.core.DaemonExecResult
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DisplaySessionCallback
import io.github.beingnoability.aegisbox.core.ExchangeExportResult
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultManager
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DesktopPointerAndFullscreenTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeSyncedPointerPosCoversFreshCenterResizeRemapReconnectPreserveAndClamping() {
        // Fresh session (prevInstId == null) -> centered
        assertEquals(
            960 to 540,
            computeSyncedPointerPos(null, 1, 1280, 720, 1920, 1080, 100, 200),
        )
        // Switching instance (prevInstId != nextInstId) -> fresh center
        assertEquals(
            640 to 360,
            computeSyncedPointerPos(1, 2, 1920, 1080, 1280, 720, 100, 200),
        )
        // Same session, geometry changed -> proportional remap (upscale & downscale)
        assertEquals(
            480 to 270,
            computeSyncedPointerPos(1, 1, 1280, 720, 1920, 1080, 320, 180),
        )
        assertEquals(
            640 to 360,
            computeSyncedPointerPos(1, 1, 1920, 1080, 1280, 720, 960, 540),
        )
        // Same session, same geometry (reconnect) -> preserve exact cursor position
        assertEquals(
            412 to 589,
            computeSyncedPointerPos(1, 1, 1280, 720, 1280, 720, 412, 589),
        )
        // Bounds clamping: negative / over-max / degenerate dimensions
        assertEquals(
            0 to 719,
            computeSyncedPointerPos(1, 1, 1280, 720, 1280, 720, -50, 9999),
        )
        assertEquals(
            1919 to 1079,
            computeSyncedPointerPos(1, 1, 1280, 720, 1920, 1080, 1280, 720),
        )
        assertEquals(
            0 to 0,
            computeSyncedPointerPos(null, 1, 0, 0, 0, 0, 50, 50),
        )
        assertEquals(
            0 to 0,
            computeSyncedPointerPos(null, 1, 1280, 720, 1, 1, 50, 50),
        )
        assertEquals(
            500 to 300,
            computeSyncedPointerPos(1, 1, 0, 720, 1280, 720, 500, 300),
        )
    }

    @Test
    fun inputControllerResetFractionalRemainderAndSyncPointerAbsolute() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val moves = mutableListOf<Pair<Int, Int>>()
        var state = DesktopUiState(desktopWidth = 1280, desktopHeight = 720, pointerX = 100, pointerY = 200)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { 42L },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = {},
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, x, y -> moves.add(x to y) },
                sendPointerButtonFn = { _, _, _ -> },
                sendKeyEventFn = { _, _, _, _ -> },
                setClipboardFn = { _, _ -> true },
            )

            // Sub-pixel remainder accumulates to 0.7; reset clears it so +0.5 stays below 1px
            ctrl.sendPointerMoveExact(0.7f, 0.7f)
            ctrl.resetFractionalRemainder()
            ctrl.sendPointerMoveExact(0.5f, 0.5f)
            advanceUntilIdle()
            assertEquals(100 to 200, state.pointerX to state.pointerY)
            assertTrue(moves.isEmpty())

            // Next +0.6 brings accumulated remainder to 1.1 -> exactly +1px step
            ctrl.sendPointerMoveExact(0.6f, 0.6f)
            advanceUntilIdle()
            assertEquals(101 to 201, state.pointerX to state.pointerY)
            assertEquals(listOf(101 to 201), moves)

            // syncPointerAbsolute clears accumulated remainder, clamps, updates state, enqueues 1 move
            moves.clear()
            ctrl.sendPointerMoveExact(0.8f, 0.8f)
            ctrl.syncPointerAbsolute(300, 400)
            advanceUntilIdle()
            assertEquals(300 to 400, state.pointerX to state.pointerY)
            assertEquals(listOf(300 to 400), moves)

            // Subsequent +0.4 does NOT immediately step because syncPointerAbsolute cleared remainder
            ctrl.sendPointerMoveExact(0.4f, 0.4f)
            advanceUntilIdle()
            assertEquals(300 to 400, state.pointerX to state.pointerY)
            assertEquals(listOf(300 to 400), moves)

            // Out-of-bounds syncPointerAbsolute clamps cleanly to 0..W-1, 0..H-1
            moves.clear()
            ctrl.syncPointerAbsolute(-25, 9999)
            advanceUntilIdle()
            assertEquals(0 to 719, state.pointerX to state.pointerY)
            assertEquals(listOf(0 to 719), moves)
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun sessionControllerDefaultsAutoFullscreenOffAndSyncsPointerOnAttachAndResize() = runTest {
        val env = createSessionEnv()
        val tex = SurfaceTexture(0)
        val surf = Surface(tex)
        try {
            env.controller.openDesktopTab(1)
            env.controller.attachDesktopSurface(1, surf, 1280, 720)
            advanceUntilIdle()

            // Fresh session starts centered and syncs X11 cursor on onGpuStatus
            assertEquals(640 to 360, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)
            val cb1 = requireNotNull(env.lastCallback)
            cb1.onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()

            assertEquals(DesktopBootPhase.READY, env.controller.desktopState.value.desktopBootPhase)
            assertTrue(env.controller.desktopState.value.desktopConnected)
            assertFalse("Auto-fullscreen MUST default to OFF", env.controller.desktopState.value.desktopFullscreen)
            assertEquals(listOf(640 to 360), env.pointerMoves)

            // Move cursor, then resize same instance 1280x720 -> 1920x1080 -> proportionally remapped & synced
            env.pointerMoves.clear()
            env.controller.sendPointerAbsolute(320, 180)
            advanceUntilIdle()
            env.pointerMoves.clear()

            env.controller.attachDesktopSurface(1, surf, 1920, 1080)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()

            assertEquals(480 to 270, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)
            assertEquals(listOf(480 to 270), env.pointerMoves)
        } finally {
            surf.release()
            tex.release()
            env.dispose()
        }
    }

    @Test
    fun sessionControllerOptInAutoFullscreenOncePerVisitAndAntiBounceLatchOnExit() = runTest {
        val env = createSessionEnv()
        val tex = SurfaceTexture(0)
        val surf = Surface(tex)
        try {
            // Enable opt-in auto-fullscreen & decoupled canvas/fullscreen orientations via WorkstationPrefsController
            val uiState = MutableStateFlow(AegisUiState())
            val prefs = WorkstationPrefsController(env.vault, uiState, env.controller)
            prefs.setDesktopAutoFullscreen(true)
            prefs.setDesktopCanvasOrientation("portrait")
            prefs.setDesktopFullscreenOrientation("sensor")
            assertTrue(uiState.value.desktopAutoFullscreen)
            assertEquals("portrait", uiState.value.desktopCanvasOrientation)
            assertEquals("portrait", env.controller.desktopState.value.canvasOrientation)
            assertEquals("sensor", uiState.value.desktopFullscreenOrientation)
            assertTrue(env.vault.getVaultSettings().desktopAutoFullscreen)
            assertEquals("portrait", env.vault.getVaultSettings().desktopCanvasOrientation)
            assertEquals("sensor", env.vault.getVaultSettings().desktopFullscreenOrientation)
            // Invalid values normalize to LANDSCAPE for both canvas & fullscreen orientations
            prefs.setDesktopCanvasOrientation("invalid_axis")
            prefs.setDesktopFullscreenOrientation("invalid_axis")
            assertEquals("landscape", uiState.value.desktopCanvasOrientation)
            assertEquals("landscape", uiState.value.desktopFullscreenOrientation)
            // toggleDesktopCanvasOrientation flips LANDSCAPE -> PORTRAIT -> LANDSCAPE (and MATCH_WINDOW -> PORTRAIT)
            assertEquals(DesktopCanvasOrientation.PORTRAIT, prefs.toggleDesktopCanvasOrientation())
            assertEquals("portrait", uiState.value.desktopCanvasOrientation)
            assertEquals(DesktopCanvasOrientation.LANDSCAPE, prefs.toggleDesktopCanvasOrientation())
            assertEquals("landscape", uiState.value.desktopCanvasOrientation)
            prefs.setDesktopCanvasOrientation("window")
            assertEquals("window", uiState.value.desktopCanvasOrientation)
            assertEquals(DesktopCanvasOrientation.PORTRAIT, prefs.toggleDesktopCanvasOrientation())
            prefs.setDesktopCanvasOrientation("landscape")

            // First visit enters fullscreen once when READY + connected
            env.controller.openDesktopTab(1)
            env.controller.attachDesktopSurface(1, surf, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertTrue(env.controller.desktopState.value.desktopFullscreen)

            // User sets a temporary fullscreen orientation override, then exits fullscreen ->
            // exiting fullscreen MUST clear sessionOrientationOverride AND latch anti-bounce!
            env.controller.setSessionOrientationOverride(DesktopOrientationMode.PORTRAIT)
            assertEquals(DesktopOrientationMode.PORTRAIT, env.controller.desktopState.value.sessionOrientationOverride)
            env.controller.setDesktopFullscreen(false)
            assertFalse(env.controller.desktopState.value.desktopFullscreen)
            assertNull(env.controller.desktopState.value.sessionOrientationOverride)

            env.controller.attachDesktopSurface(1, surf, 1280, 680)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            env.controller.maybeAutoEnterFullscreen()
            advanceUntilIdle()
            assertFalse("Exiting fullscreen must latch anti-bounce for this visit", env.controller.desktopState.value.desktopFullscreen)

            // Leaving Desktop (expectedSurface == null) resets visit latch so next visit can auto-enter once again
            env.controller.detachDesktopSurface(expectedSurface = null)
            advanceUntilIdle()
            env.controller.attachDesktopSurface(1, surf, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertTrue("New visit after leaving Desktop should auto-enter fullscreen once", env.controller.desktopState.value.desktopFullscreen)
        } finally {
            surf.release()
            tex.release()
            env.dispose()
        }
    }

    @Test
    fun transientSurfaceDestroyedPreservesSessionOverrideWhileLeavingDesktopAndSyncResetClearIt() = runTest {
        val env = createSessionEnv()
        val tex1 = SurfaceTexture(0)
        val surf1 = Surface(tex1)
        val tex2 = SurfaceTexture(1)
        val surf2 = Surface(tex2)
        try {
            env.controller.applyWorkstationPrefs("auto", "125", "trackpad", false, autoFullscreen = true, reconfigureIfChanged = false)
            env.controller.openDesktopTab(1)
            env.controller.attachDesktopSurface(1, surf1, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertTrue(env.controller.desktopState.value.desktopFullscreen)

            // User exits fullscreen and sets a per-session landscape override
            env.controller.setDesktopFullscreen(false)
            env.controller.setSessionOrientationOverride(DesktopOrientationMode.LANDSCAPE)
            assertEquals(DesktopOrientationMode.LANDSCAPE, env.controller.desktopState.value.sessionOrientationOverride)

            // Transient surfaceDestroyed (screen lock) MUST preserve sessionOrientationOverride & anti-bounce latch
            env.controller.detachDesktopSurface(expectedSurface = surf1)
            advanceUntilIdle()
            assertEquals(DesktopOrientationMode.LANDSCAPE, env.controller.desktopState.value.sessionOrientationOverride)

            // Screen unlock re-attaches surface -> override stays LANDSCAPE and fullscreen stays OFF (no bounce!)
            env.controller.attachDesktopSurface(1, surf2, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertEquals(DesktopOrientationMode.LANDSCAPE, env.controller.desktopState.value.sessionOrientationOverride)
            assertFalse(env.controller.desktopState.value.desktopFullscreen)

            // Leaving Desktop (expectedSurface == null) clears sessionOrientationOverride & resets visit latch
            env.controller.detachDesktopSurface(expectedSurface = null)
            advanceUntilIdle()
            assertNull(env.controller.desktopState.value.sessionOrientationOverride)

            // detachDesktopSurfaceSync resets pointerSyncedInstId, override, visit latch & fractional remainder
            env.controller.attachDesktopSurface(1, surf2, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            env.controller.setSessionOrientationOverride(DesktopOrientationMode.PORTRAIT)
            env.controller.sendPointerAbsolute(100, 100)
            env.controller.sendPointerMoveExact(0.8f, 0.8f)
            advanceUntilIdle()

            env.controller.detachDesktopSurfaceSync()
            assertNull(env.controller.desktopState.value.sessionOrientationOverride)
            assertFalse(env.controller.desktopState.value.desktopFullscreen)
            assertNull(env.controller.desktopState.value.desktopInstanceId)

            // Re-attaching after sync reset centers pointer fresh and starts with zero fractional remainder
            env.controller.attachDesktopSurface(1, surf2, 1280, 720)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertEquals(640 to 360, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)
            env.controller.sendPointerMoveExact(0.4f, 0.4f)
            advanceUntilIdle()
            assertEquals(640 to 360, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)

            // toggleTouchpadMode and inputMode change via applyWorkstationPrefs reset fractional remainder
            // Current remainder is 0.4; adding +0.4 reaches 0.8 (< 1.0, no step yet)
            env.controller.sendPointerMoveExact(0.4f, 0.4f)
            env.controller.toggleTouchpadMode() // resets 0.8 -> 0.0
            env.controller.sendPointerMoveExact(0.4f, 0.4f) // 0.0 + 0.4 = 0.4 < 1.0 (would be 1.2 if not reset)
            advanceUntilIdle()
            assertEquals(640 to 360, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)

            env.controller.sendPointerMoveExact(0.4f, 0.4f) // 0.4 + 0.4 = 0.8 < 1.0
            env.controller.applyWorkstationPrefs("auto", "125", "trackpad", false, reconfigureIfChanged = false) // inputMode changed direct -> trackpad, resets 0.8 -> 0.0
            env.controller.sendPointerMoveExact(0.4f, 0.4f) // 0.0 + 0.4 = 0.4 < 1.0 (would be 1.2 if not reset)
            advanceUntilIdle()
            assertEquals(640 to 360, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)

            // Confirm +0.7 on top of 0.4 crosses 1.0 and steps to (641, 361)
            env.controller.sendPointerMoveExact(0.7f, 0.7f)
            advanceUntilIdle()
            assertEquals(641 to 361, env.controller.desktopState.value.pointerX to env.controller.desktopState.value.pointerY)
        } finally {
            surf1.release()
            tex1.release()
            surf2.release()
            tex2.release()
            env.dispose()
        }
    }

    @Test
    fun decoupledLandscapeCanvasAttachesAtRefResolutionAndResizesToFullscreenWithZeroReconfigures() = runTest {
        val env = createSessionEnv()
        val tex = SurfaceTexture(0)
        val surf = Surface(tex)
        try {
            val uiState = MutableStateFlow(AegisUiState())
            val prefs = WorkstationPrefsController(env.vault, uiState, env.controller)
            prefs.syncFromVault()
            assertEquals("landscape", env.controller.desktopState.value.canvasOrientation)

            // Provide reference display bounds (order-normalized: short/long -> 2480x1116)
            env.controller.updateReferenceDisplayBounds(1116, 2480)
            assertEquals(2480, env.controller.desktopState.value.refDisplayLongPx)
            assertEquals(1116, env.controller.desktopState.value.refDisplayShortPx)

            // Attach windowed portrait (1116x1860) with default AUTO_FIT + 125% + LANDSCAPE canvas -> 1984x892
            env.controller.openDesktopTab(1)
            env.controller.attachDesktopSurfaceAdaptive(1, surf, 1116, 1860)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()

            assertEquals(1984, env.controller.desktopState.value.desktopWidth)
            assertEquals(892, env.controller.desktopState.value.desktopHeight)
            assertEquals(1, env.createSessionCount)
            assertEquals(1, env.daemon.launchPresenterCount)

            // Resize viewport to fullscreen landscape (2480x1116) -> ZERO RandR reconfigures / presenter restarts!
            env.controller.updateDesktopSurfaceSize(2480, 1116, imeVisible = false)
            advanceUntilIdle()
            assertEquals(1984, env.controller.desktopState.value.desktopWidth)
            assertEquals(892, env.controller.desktopState.value.desktopHeight)
            assertEquals(2480, env.controller.desktopState.value.surfaceViewWidth)
            assertEquals(1116, env.controller.desktopState.value.surfaceViewHeight)
            assertEquals(1, env.createSessionCount)
            assertEquals(1, env.daemon.launchPresenterCount)

            // Return to windowed portrait (1116x1860) -> still ZERO RandR reconfigures!
            env.controller.updateDesktopSurfaceSize(1116, 1860, imeVisible = false)
            advanceUntilIdle()
            assertEquals(1984, env.controller.desktopState.value.desktopWidth)
            assertEquals(892, env.controller.desktopState.value.desktopHeight)
            assertEquals(1, env.createSessionCount)
            assertEquals(1, env.daemon.launchPresenterCount)

            // Changing reference bounds (e.g. cutout safe-area toggle) DOES reconfigure to 1904x892
            env.controller.updateReferenceDisplayBounds(2380, 1116)
            advanceUntilIdle()
            assertEquals(1904, env.controller.desktopState.value.desktopWidth)
            assertEquals(892, env.controller.desktopState.value.desktopHeight)
            assertEquals(2, env.createSessionCount)
            assertEquals(2, env.daemon.launchPresenterCount)

            // Explicit canvas orientation flip LANDSCAPE -> PORTRAIT reconfigures live to 892x1904
            prefs.toggleDesktopCanvasOrientation()
            advanceUntilIdle()
            assertEquals(892, env.controller.desktopState.value.desktopWidth)
            assertEquals(1904, env.controller.desktopState.value.desktopHeight)
            assertEquals(3, env.createSessionCount)
            assertEquals(3, env.daemon.launchPresenterCount)
        } finally {
            surf.release()
            tex.release()
            env.dispose()
        }
    }

    @Test
    fun toggleDesktopCanvasOrientationCoversAllFourTransitions() = runTest {
        val env = createSessionEnv()
        try {
            val uiState = MutableStateFlow(AegisUiState())
            val prefs = WorkstationPrefsController(env.vault, uiState, env.controller)

            // 1. MATCH_WINDOW while currently portrait -> jumps directly to LANDSCAPE
            prefs.setDesktopCanvasOrientation(DesktopCanvasOrientation.MATCH_WINDOW.id)
            assertEquals(
                DesktopCanvasOrientation.LANDSCAPE,
                prefs.toggleDesktopCanvasOrientation(currentlyPortrait = true),
            )
            assertEquals(DesktopCanvasOrientation.LANDSCAPE.id, uiState.value.desktopCanvasOrientation)

            // 2. LANDSCAPE -> flips to PORTRAIT
            assertEquals(
                DesktopCanvasOrientation.PORTRAIT,
                prefs.toggleDesktopCanvasOrientation(currentlyPortrait = false),
            )
            assertEquals(DesktopCanvasOrientation.PORTRAIT.id, uiState.value.desktopCanvasOrientation)

            // 3. PORTRAIT -> flips to LANDSCAPE
            assertEquals(
                DesktopCanvasOrientation.LANDSCAPE,
                prefs.toggleDesktopCanvasOrientation(currentlyPortrait = true),
            )
            assertEquals(DesktopCanvasOrientation.LANDSCAPE.id, uiState.value.desktopCanvasOrientation)

            // 4. MATCH_WINDOW while currently landscape -> jumps directly to PORTRAIT
            prefs.setDesktopCanvasOrientation(DesktopCanvasOrientation.MATCH_WINDOW.id)
            assertEquals(
                DesktopCanvasOrientation.PORTRAIT,
                prefs.toggleDesktopCanvasOrientation(currentlyPortrait = false),
            )
            assertEquals(DesktopCanvasOrientation.PORTRAIT.id, uiState.value.desktopCanvasOrientation)
        } finally {
            env.dispose()
        }
    }

    @Test
    fun portraitWindowedToFullscreenCoalescesSystemBarAnimationAndHandles48PxInsetDelta() = runTest {
        val env = createSessionEnv()
        val tex = SurfaceTexture(0)
        val surf = Surface(tex)
        try {
            val uiState = MutableStateFlow(AegisUiState())
            val prefs = WorkstationPrefsController(env.vault, uiState, env.controller)
            prefs.setDesktopCanvasOrientation(DesktopCanvasOrientation.MATCH_WINDOW.id)

            // Attach portrait windowed (1056x1760 @ 125% -> 844x1408)
            env.controller.openDesktopTab(1)
            env.controller.attachDesktopSurfaceAdaptive(1, surf, 1056, 1760)
            advanceUntilIdle()
            requireNotNull(env.lastCallback).onGpuStatus(1, true, "Turnip")
            advanceUntilIdle()
            assertEquals(844, env.controller.desktopState.value.desktopWidth)
            assertEquals(1408, env.controller.desktopState.value.desktopHeight)
            assertEquals(1, env.createSessionCount)

            // Enter portrait fullscreen: chrome hides at t=0, status bar at t=200ms, 48px gesture pill at t=400ms
            env.controller.setDesktopFullscreen(true)
            env.controller.updateDesktopSurfaceSize(1116, 2320, imeVisible = false)
            advanceTimeBy(200L)
            assertEquals("Must not fire intermediate RandR resize mid-animation", 1, env.createSessionCount)

            env.controller.updateDesktopSurfaceSize(1116, 2432, imeVisible = false)
            advanceTimeBy(200L)
            assertEquals("Must stay coalesced across system-bar hide steps", 1, env.createSessionCount)

            env.controller.updateDesktopSurfaceSize(1116, 2480, imeVisible = false)
            advanceUntilIdle()

            // Exactly ONE settled fullscreen reconfigure at final 1116x2480 -> 892x1984
            assertEquals(2, env.createSessionCount)
            assertEquals(2, env.daemon.launchPresenterCount)
            assertEquals(892, env.controller.desktopState.value.desktopWidth)
            assertEquals(1984, env.controller.desktopState.value.desktopHeight)

            // Subsequent standalone 48px gesture-pill delta (IME closed) MUST NOT be dropped
            env.controller.updateDesktopSurfaceSize(1116, 2432, imeVisible = false)
            advanceUntilIdle()
            assertEquals(3, env.createSessionCount)
            assertEquals(892, env.controller.desktopState.value.desktopWidth)
            assertEquals(1946, env.controller.desktopState.value.desktopHeight)
        } finally {
            surf.release()
            tex.release()
            env.dispose()
        }
    }

    private class SessionEnv(
        val vault: VaultManager,
        val controller: DesktopSessionController,
        val daemon: StubDesktopDaemon,
        val ctrlScope: CoroutineScope,
        val pointerMoves: MutableList<Pair<Int, Int>>,
        val createSessionCountRef: () -> Int,
        val callbackRef: () -> DisplaySessionCallback?,
    ) {
        val lastCallback: DisplaySessionCallback? get() = callbackRef()
        val createSessionCount: Int get() = createSessionCountRef()
        fun dispose() {
            controller.stopWatchingExternalDisplays()
            ctrlScope.cancel()
        }
    }

    private fun TestScope.createSessionEnv(): SessionEnv {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vault = VaultManager(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
        val tokenManager = KeystoreTokenManager(app)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val pointerMoves = mutableListOf<Pair<Int, Int>>()
        val nextHandle = AtomicLong(100L)
        var createSessionCalls = 0
        var capturedCb: DisplaySessionCallback? = null

        val daemon = StubDesktopDaemon()
        val liveStatuses = mapOf(
            1 to LiveInstanceStatus(
                id = 1,
                name = "debian",
                state = "Running",
                laneAUid = 8001,
                securityTier = "L3LandlockV6",
                leaderPid = 1001,
                taskCount = 2,
                memoryBytes = 64L * 1024 * 1024,
            ),
        )

        val controller = DesktopSessionController(
            app = app,
            scope = ctrlScope,
            daemon = daemon,
            vault = vault,
            tokenManager = tokenManager,
            activeMaintenanceIds = mutableSetOf(),
            hostStorageProvider = { HostStorageSnapshot() },
            liveStatusesProvider = { liveStatuses },
            onOpenWorkspaceDesktop = {},
            onConfigsMutated = {},
            onRefreshTelemetry = {},
            onStatusBanner = {},
            pageSizeProvider = { 4096L },
            ioDispatcher = dispatcher,
            desktopInputDispatcher = dispatcher,
            isSurfaceValidFn = { true },
            createDisplaySessionFn = { _, _, _, _, _, _, _, _, cb ->
                createSessionCalls++
                capturedCb = cb
                nextHandle.incrementAndGet()
            },
            destroyDisplaySessionFn = {},
            updateViewportFn = { _, _, _, _, _, _, _, _, _ -> },
            updateSurfaceSizeFn = { _, _, _ -> },
            sendPointerMoveFn = { _, x, y -> pointerMoves.add(x to y) },
            setClipboardSyncFn = { _, _ -> true },
        )
        assertNotNull(controller)
        return SessionEnv(vault, controller, daemon, ctrlScope, pointerMoves, { createSessionCalls }) { capturedCb }
    }

    private class StubDesktopDaemon : DaemonGateway {
        var launchPresenterCount: Int = 0
        override val isConnected: Boolean = true
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun listInstances(): List<LiveInstanceStatus> = emptyList()
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun createPod(podId: String, name: String, dnsPort: Int, proxyUrl: String?, netRelaySockPath: String?, netRelayToken: String?): LivePodStatus = throw UnsupportedOperationException()
        override fun stopPod(podId: String) {}
        override fun listPods(): List<LivePodStatus> = emptyList()
        override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {}
        override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
        override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
        override fun formatVolume(volumeName: String, volumeImagePath: String) {}
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?, timezone: String?, tzPosix: String?) {}
        override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?, timezone: String?, tzPosix: String?, netRelaySockPath: String?, netRelayToken: String?, publishedPorts: List<OciPortConfig>) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun setPowerProfile(id: Int, profile: String) {}
        override fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun createCheckpoint(deltaPath: String, label: String) {}
        override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
        override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String = ""
        override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> = emptyList()
        override fun exportExchangeFileToStream(id: Int, guestFilename: String, out: OutputStream, onProgress: (Long) -> Unit): ExchangeExportResult = ExchangeExportResult(guestFilename, 0L)
        override fun launchPresenter(id: Int, displaySockPath: String, width: Int, height: Int, token: String, testPattern: Boolean, refreshHz: Int, dpi: Int): String {
            launchPresenterCount++
            return ""
        }
        override fun stopPresenter(id: Int) {}
        override fun stopInstance(id: Int) {}
        override fun freezeInstance(id: Int) {}
        override fun thawInstance(id: Int) {}
        override fun trimInstance(id: Int): StorageOpResultDto = StorageOpResultDto()
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult {
            val cmd = argv.lastOrNull().orEmpty()
            return if (cmd.contains(".xinitrc")) {
                DaemonExecResult(1, "", "")
            } else {
                DaemonExecResult(0, "X11_DESKTOP_LAUNCHED", "")
            }
        }
        override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle = throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
