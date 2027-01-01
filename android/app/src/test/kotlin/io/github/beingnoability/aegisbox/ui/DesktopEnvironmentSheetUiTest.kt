package io.github.beingnoability.aegisbox.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.ui.components.DiskCapacitySelector
import io.github.beingnoability.aegisbox.ui.linux.DesktopEnvironmentSheet
import io.github.beingnoability.aegisbox.ui.linux.DesktopProfileSegmentedPicker
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopFloatingControlBall
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHiddenFullscreenHintPill
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopPreWarmOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DesktopEnvironmentSheetUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun segmentedPickerFitsNarrow360dpAt130FontScaleWithoutClipping() {
        var selected = DesktopProfiles.ID_OPENBOX
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.size(360.dp, 640.dp).testTag("narrow_root")) {
                        var cur by remember { mutableStateOf(DesktopProfiles.ID_OPENBOX) }
                        DesktopProfileSegmentedPicker(
                            selectedProfile = cur,
                            onSelect = {
                                cur = it
                                selected = it
                            },
                            testTagPrefix = "pick_de",
                        )
                    }
                }
            }
        }
        val rootBounds = rule.onNodeWithTag("narrow_root").getUnclippedBoundsInRoot()
        for (id in listOf("openbox", "xfce", "lxqt")) {
            val b = rule.onNodeWithTag("pick_de_$id").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("pick_de_$id right ${b.right} exceeds ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }

        rule.onNodeWithTag("pick_de_xfce").performClick()
        rule.waitForIdle()
        assertEquals("xfce", selected)

        rule.onNodeWithTag("pick_de_lxqt").performClick()
        rule.waitForIdle()
        assertEquals("lxqt", selected)
    }

    @Test
    fun desktopSheetTriggersInstallOrSwitchAndCancelCleanly() {
        val cfg = InstanceConfig(
            id = 1,
            name = "debian-13",
            distro = "Debian 13",
            sizeGb = 32,
            imagePath = "/tmp/rootfs.img",
            desktopProfile = "openbox",
        )
        var probed = false
        var selectedAction: Pair<String, Boolean>? = null
        var cancelCalled = false

        val stateInstalling = mutableStateOf(
            DesktopUiState(
                installedDesktopProfilesByInstance = mapOf(1 to setOf("openbox")),
                guestFreeMbByInstance = mapOf(1 to 14200L),
            )
        )

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                DesktopEnvironmentSheet(
                    cfg = cfg,
                    running = true,
                    isFrozen = false,
                    daemonConnected = true,
                    busy = false,
                    desktop = stateInstalling.value,
                    onProbe = { probed = true },
                    onSaveDefaultOnly = {},
                    onInstallOrSwitch = { p, open -> selectedAction = p to open },
                    onCancelInstall = { cancelCalled = true },
                    onDismiss = {},
                )
            }
        }

        rule.waitForIdle()
        assertTrue("Sheet should probe installed desktops when running", probed)
        rule.onNodeWithTag("de_option_xfce").performScrollTo().performClick()
        rule.onNodeWithTag("de_sheet_primary_btn").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("xfce" to true, selectedAction)

        // Transition into active ExecStream install -> progress card, live pkg count & Cancel button appear
        stateInstalling.value = stateInstalling.value.copy(
            desktopInstallInstanceId = 1,
            desktopInstallProfileId = "xfce",
            desktopInstallStage = DesktopInstallStage.DOWNLOADING,
            desktopInstallProgress = 0.48f,
            desktopInstallPkgCount = 142,
            desktopInstallDetail = "[#142] Get:142 xfwm4",
            desktopInstallLogs = listOf("Get:142 xfwm4"),
            desktopInstallCancellable = true,
        )
        rule.waitForIdle()
        rule.onNodeWithTag("de_sheet_progress_card").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Downloading desktop packages (#142)…").assertIsDisplayed()
        rule.onNodeWithTag("de_sheet_cancel_btn").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(cancelCalled)
    }

    @Test
    fun desktopSheetSkipsProbeOnFrozenHostIsolatesErrorsPerInstanceAndShowsFailureLogs() {
        val cfgFrozen = InstanceConfig(
            id = 2,
            name = "ubuntu-paused",
            distro = "Ubuntu 24.04",
            sizeGb = 16,
            imagePath = "/tmp/u.img",
            desktopProfile = "openbox",
        )
        var probed = false
        var savedDefault: String? = null
        val ds = DesktopUiState(
            // Error on instance #1 MUST NOT bleed onto instance #2!
            desktopInstallErrorByInstance = mapOf(
                1 to UiText.Dynamic("Instance 1 error must not leak"),
                2 to UiText.Dynamic("Instance 2 space error"),
            ),
            desktopInstallLogsByInstance = mapOf(
                2 to listOf("E: Write error - write (28: No space left on device)"),
            ),
        )

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                DesktopEnvironmentSheet(
                    cfg = cfgFrozen,
                    running = false,
                    isFrozen = true,
                    daemonConnected = true,
                    busy = false,
                    desktop = ds,
                    onProbe = { probed = true },
                    onSaveDefaultOnly = { savedDefault = it },
                    onInstallOrSwitch = { _, _ -> },
                    onCancelInstall = {},
                    onDismiss = {},
                )
            }
        }

        rule.waitForIdle()
        assertFalse("Frozen host MUST NOT invoke onProbe() (prevents frozen-cgroup deadlock)", probed)
        rule.onNodeWithTag("de_sheet_error_text").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Instance 2 space error").assertIsDisplayed()
        rule.onNodeWithTag("de_sheet_error_logs_toggle").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("E: Write error - write (28: No space left on device)").performScrollTo().assertIsDisplayed()

        rule.onNodeWithTag("de_option_lxqt").performScrollTo().performClick()
        rule.onNodeWithTag("de_sheet_save_default_btn").performScrollTo().performClick()
        assertEquals("lxqt", savedDefault)
    }

    @Test
    fun preWarmOverlayNarrow360dpAt130FontScaleRendersCancelFailureLogsAndUnclippedDualButtons() {
        var cancelled = false
        var fellBack = false
        var retried = false
        val ds = mutableStateOf(
            DesktopUiState(
                desktopInstanceId = 1,
                activeDesktopProfile = "xfce",
                desktopBootPhase = DesktopBootPhase.INSTALLING_DESKTOP,
                desktopInstallStage = DesktopInstallStage.INSTALLING,
                desktopInstallProgress = 0.65f,
                desktopInstallPkgCount = 142,
                desktopInstallDetail = "[#142] Unpacking xfce4-panel",
                desktopInstallLogs = listOf("Unpacking xfce4-panel", "Setting up xfwm4"),
                desktopInstallLogsByInstance = mapOf(1 to listOf("Unpacking xfce4-panel", "Setting up xfwm4")),
                desktopInstallCancellable = true,
            )
        )

        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                    Box(Modifier.size(360.dp, 640.dp).testTag("narrow_overlay_root")) {
                        DesktopPreWarmOverlay(
                            visible = true,
                            desktop = ds.value,
                            onRetry = { retried = true },
                            onCancelInstall = { cancelled = true },
                            onFallbackOpenbox = { fellBack = true },
                        )
                    }
                }
            }
        }

        rule.onNodeWithText("Installing desktop components (#142)…").assertIsDisplayed()
        rule.onNodeWithTag("desktop_boot_cancel_btn").assertIsDisplayed().performClick()
        assertTrue(cancelled)

        // Transition to FAILED on XFCE -> Retry + Use Lightweight Desktop + failure Details drawer must fit cleanly in 360dp @ 1.3x!
        ds.value = ds.value.copy(
            desktopBootPhase = DesktopBootPhase.FAILED,
            desktopBootError = UiText.Dynamic("Mirror timeout"),
            desktopInstallCancellable = false,
        )
        rule.waitForIdle()
        val cardBounds = rule.onNodeWithTag("desktop_prewarm_card").getUnclippedBoundsInRoot()
        val retryBounds = rule.onNodeWithTag("desktop_boot_retry_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val fallbackBounds = rule.onNodeWithTag("desktop_boot_fallback_openbox_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Retry button right ${retryBounds.right} must stay inside card ${cardBounds.right}", retryBounds.right <= cardBounds.right + 1.dp)
        assertTrue("Fallback and Retry must not overlap", fallbackBounds.right <= retryBounds.left + 1.dp)
        assertTrue("Retry button height ${retryBounds.bottom - retryBounds.top} must not wrap vertically", (retryBounds.bottom - retryBounds.top) <= 64.dp)

        rule.onNodeWithTag("desktop_boot_error_logs_toggle").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_boot_fallback_openbox_btn").performClick()
        rule.onNodeWithTag("desktop_boot_retry_btn").performClick()
        assertTrue(fellBack)
        assertTrue(retried)
    }

    @Test
    fun floatingControlBallHidesOuterBallWhenMenuExpandedAndRestoresOnClose() {
        var rotateClicks = 0
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                val density = LocalDensity.current
                val widthPx = with(density) { 360.dp.toPx() }
                val heightPx = with(density) { 640.dp.toPx() }
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        DesktopFloatingControlBall(
                            desktop = DesktopUiState(desktopConnected = true),
                            containerWidthPx = widthPx,
                            containerHeightPx = heightPx,
                            showImeBar = false,
                            onToggleFullscreen = {},
                            onToggleTouchpad = {},
                            onSelectPreset = {},
                            onToggleFps = {},
                            onToggleIme = {},
                            onPasteClipboard = {},
                            onToggleExternalMonitor = {},
                            onReconnect = {},
                            onToggleRotate = { rotateClicks++ },
                            hudStyle = DesktopHudStyle.EDGE_TAB,
                        )
                    }
                }
            }
        }

        rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_menu").assertIsDisplayed()
        rule.onNodeWithTag("desktop_floating_ball").assertDoesNotExist()
        rule.onNodeWithText("Rotate canvas", substring = true).assertIsDisplayed()

        // Closing panel restores floating ball cleanly (only one Close icon exists!)
        rule.onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_floating_ball").assertIsDisplayed()

        // Re-open and tap Rotate canvas
        rule.onNodeWithTag("desktop_floating_ball").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Rotate canvas", substring = true).performClick()
        assertEquals(1, rotateClicks)
    }

    @Test
    fun hiddenFullscreenHintPillDisplaysWhenVisibleAndHidesWhenDismissed() {
        var visible by mutableStateOf(true)
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    DesktopHiddenFullscreenHintPill(visible = visible)
                }
            }
        }
        rule.onNodeWithTag("desktop_hud_hidden_fullscreen_hint").assertIsDisplayed()
        rule.runOnIdle { visible = false }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_hidden_fullscreen_hint").assertDoesNotExist()
    }

    @Test
    fun diskCapacitySelectorOutOfRangeDisplaysRangeErrorSupportingText() {
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                var sizeGb by remember { mutableIntStateOf(32) }
                DiskCapacitySelector(
                    sizeGb = sizeGb,
                    minGb = 2,
                    safeMaxGb = 120,
                    hostAvailBytes = 140L * DiskStorageStats.GIB,
                    presets = listOf(16, 32, 64),
                    onSelectGb = { sizeGb = it },
                    testTagPrefix = "cap_err",
                )
            }
        }

        rule.onNodeWithTag("cap_err_custom_chip").performClick()
        rule.onNodeWithTag("cap_err_custom_input").performTextReplacement("500")
        rule.waitForIdle()
        rule.onNodeWithTag("cap_err_custom_error", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Enter an integer between 2 and 120 GB", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun desktopOrientationEffectResolvesAppliesRestoresAndCancelsCleanly() {
        // Pure orientation request mapping
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            resolveDesktopRequestedOrientation(DesktopOrientationMode.AUTO),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            resolveDesktopRequestedOrientation(DesktopOrientationMode.LANDSCAPE),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            resolveDesktopRequestedOrientation(DesktopOrientationMode.PORTRAIT),
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            resolveDesktopRequestedOrientation(DesktopOrientationMode.SENSOR),
        )

        // Pure restore-step computation
        assertEquals(
            emptyList<Int>(),
            resolveOrientationRestoreSteps(
                DesktopOrientationMode.AUTO,
                Configuration.ORIENTATION_PORTRAIT,
                Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
        assertEquals(
            listOf(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            resolveOrientationRestoreSteps(
                DesktopOrientationMode.LANDSCAPE,
                Configuration.ORIENTATION_PORTRAIT,
                Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
        assertEquals(
            listOf(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            resolveOrientationRestoreSteps(
                DesktopOrientationMode.SENSOR,
                Configuration.ORIENTATION_PORTRAIT,
                Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
        assertEquals(
            listOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            resolveOrientationRestoreSteps(
                DesktopOrientationMode.LANDSCAPE,
                Configuration.ORIENTATION_LANDSCAPE,
                Configuration.ORIENTATION_LANDSCAPE,
            ),
        )
        assertEquals(
            listOf(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            resolveOrientationRestoreSteps(
                DesktopOrientationMode.PORTRAIT,
                Configuration.ORIENTATION_LANDSCAPE,
                Configuration.ORIENTATION_PORTRAIT,
            ),
        )

        var hostActivity: Activity? = null
        val isDesktopActive = mutableStateOf(false)
        val effectiveMode = mutableStateOf(DesktopOrientationMode.AUTO)

        rule.setContent {
            hostActivity = LocalActivity.current
            DesktopOrientationEffect(
                isDesktopActive = isDesktopActive.value,
                effectiveMode = effectiveMode.value,
                releaseDelayMs = 500L,
            )
        }
        rule.waitForIdle()
        val act = requireNotNull(hostActivity)

        // 1. AUTO mode -> 0 writes to requestedOrientation on both enter and exit
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_PORTRAIT
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_BEHIND
            effectiveMode.value = DesktopOrientationMode.AUTO
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_BEHIND, act.requestedOrientation)
        rule.runOnUiThread { isDesktopActive.value = false }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_BEHIND, act.requestedOrientation)

        // 2. Portrait phone entering LANDSCAPE -> 2-step restore to portrait then UNSPECIFIED
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_PORTRAIT
            effectiveMode.value = DesktopOrientationMode.LANDSCAPE
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)

        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            isDesktopActive.value = false
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, act.requestedOrientation)

        // 3. Portrait phone entering SENSOR & tilted to landscape -> 2-step restore to portrait then UNSPECIFIED
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_PORTRAIT
            effectiveMode.value = DesktopOrientationMode.SENSOR
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, act.requestedOrientation)

        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            isDesktopActive.value = false
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, act.requestedOrientation)

        // 4. Landscape tablet entering LANDSCAPE -> immediate 1-step UNSPECIFIED without portrait yank
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            effectiveMode.value = DesktopOrientationMode.LANDSCAPE
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)

        rule.runOnUiThread { isDesktopActive.value = false }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, act.requestedOrientation)

        // 5. Landscape tablet entering PORTRAIT -> 2-step restore to landscape then UNSPECIFIED
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            effectiveMode.value = DesktopOrientationMode.PORTRAIT
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)

        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_PORTRAIT
            isDesktopActive.value = false
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, act.requestedOrientation)

        // 6. Re-entering Desktop during 500ms restore delay cancels pending UNSPECIFIED release cleanly
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_PORTRAIT
            effectiveMode.value = DesktopOrientationMode.LANDSCAPE
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)

        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            isDesktopActive.value = false
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)

        rule.mainClock.advanceTimeBy(150L)
        rule.runOnUiThread {
            effectiveMode.value = DesktopOrientationMode.LANDSCAPE
            isDesktopActive.value = true
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, act.requestedOrientation)

        // 6b. Clearing session override (effectiveMode LANDSCAPE -> AUTO) mid-restore MUST NOT cancel UNSPECIFIED release
        rule.runOnUiThread {
            act.resources.configuration.orientation = Configuration.ORIENTATION_LANDSCAPE
            isDesktopActive.value = false
        }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(50L)
        rule.runOnUiThread { effectiveMode.value = DesktopOrientationMode.AUTO }
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, act.requestedOrientation)

        // 7. DesktopUiState.withSessionOrientationOverride & withDesktopFullscreen invariants
        var st = DesktopUiState()
        assertNull(st.sessionOrientationOverride)
        assertFalse(st.desktopFullscreen)

        st = st.withSessionOrientationOverride(DesktopOrientationMode.LANDSCAPE)
        assertEquals(DesktopOrientationMode.LANDSCAPE, st.sessionOrientationOverride)
        assertFalse(st.desktopFullscreen)

        st = st.withDesktopFullscreen(true)
        assertTrue(st.desktopFullscreen)
        assertEquals(DesktopOrientationMode.LANDSCAPE, st.sessionOrientationOverride)

        st = st.withDesktopFullscreen(false)
        assertFalse(st.desktopFullscreen)
        assertEquals(DesktopOrientationMode.LANDSCAPE, st.sessionOrientationOverride)

        st = st.withSessionOrientationOverride(null)
        assertNull(st.sessionOrientationOverride)
    }
}
