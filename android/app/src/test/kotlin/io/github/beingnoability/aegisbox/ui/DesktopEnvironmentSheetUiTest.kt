package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.ui.linux.DesktopEnvironmentSheet
import io.github.beingnoability.aegisbox.ui.linux.DesktopProfileSegmentedPicker
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopPreWarmOverlay
import org.junit.Assert.assertEquals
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
    fun segmentedPickerSwitchesAcrossThreeOrthogonalTiers() {
        var selected = DesktopProfiles.ID_OPENBOX
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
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

        // Transition into active ExecStream install -> progress card & Cancel button appear
        stateInstalling.value = stateInstalling.value.copy(
            desktopInstallInstanceId = 1,
            desktopInstallProfileId = "xfce",
            desktopInstallStage = DesktopInstallStage.DOWNLOADING,
            desktopInstallProgress = 0.48f,
            desktopInstallDetail = "Get:12 xfwm4",
            desktopInstallCancellable = true,
        )
        rule.waitForIdle()
        rule.onNodeWithTag("de_sheet_progress_card").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("de_sheet_cancel_btn").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(cancelCalled)
    }

    @Test
    fun preWarmOverlayExposesCancelDuringInstallAndOpenboxFallbackOnXfceFailure() {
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
                desktopInstallDetail = "Unpacking xfce4-panel",
                desktopInstallCancellable = true,
            )
        )

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                Box(Modifier.fillMaxSize()) {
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

        rule.onNodeWithTag("desktop_boot_cancel_btn").assertIsDisplayed().performClick()
        assertTrue(cancelled)

        // Transition to FAILED on XFCE -> both Retry and Use Lightweight Desktop escape buttons appear
        ds.value = ds.value.copy(
            desktopBootPhase = DesktopBootPhase.FAILED,
            desktopBootError = UiText.Dynamic("Mirror timeout"),
            desktopInstallCancellable = false,
        )
        rule.waitForIdle()
        rule.onNodeWithText("Mirror timeout").assertIsDisplayed()
        rule.onNodeWithTag("desktop_boot_fallback_openbox_btn").assertIsDisplayed().performClick()
        rule.onNodeWithTag("desktop_boot_retry_btn").assertIsDisplayed().performClick()
        assertTrue(fellBack)
        assertTrue(retried)
    }
}
