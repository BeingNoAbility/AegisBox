package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.settings.GraphicsDriversSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.PowerSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.settings.openBatteryOptimizationSettings
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class TurnipRuntimeUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun setNarrowContent(
        themeMode: AegisThemeMode = AegisThemeMode.DARK,
        content: @Composable () -> Unit,
    ) {
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = themeMode) {
                    Box(modifier = Modifier.fillMaxSize().testTag("narrow_viewport")) {
                        content()
                    }
                }
            }
        }
    }

    private fun assertWithinViewportWidth(tag: String, rootBounds: DpRect) {
        val bounds = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("$tag left ${bounds.left} clipped past ${rootBounds.left}", bounds.left >= rootBounds.left - 1.dp)
        assertTrue("$tag right ${bounds.right} clipped past ${rootBounds.right}", bounds.right <= rootBounds.right + 1.dp)
    }

    @Test
    fun nonKgslOrX86DeviceHidesOfficialTurnipCardAndDetailCta() {
        val view = mutableStateOf(0)
        setNarrowContent {
            if (view.value == 0) {
                GraphicsDriversSettingsScreen(
                    state = AegisUiState(daemonConnected = true),
                    onBack = {},
                    turnipState = TurnipRuntimeUiState(),
                    supportsOfficialTurnip = false,
                )
            } else {
                InstanceDetailScreen(
                    cfg = InstanceConfig(id = 1, name = "ubuntu-dev", distro = "Ubuntu 24.04", sizeGb = 16, gpuMode = "auto"),
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {}, onSetDriverProfile = {}, onSetSudoPolicy = {}, onCopySudoToken = {},
                    onSetPowerProfile = {}, onToggleAutoStart = {}, onToggleOciCtl = {},
                    onCreateCheckpoint = {}, onRollbackCheckpoint = {}, onCommitCheckpoint = {},
                    onSendSafFile = {}, onTrim = {}, onExportBackup = {}, onDelete = {},
                    supportsOfficialTurnip = false,
                    officialTurnipVersion = null,
                )
            }
        }

        rule.onNodeWithTag("official_turnip_card").assertDoesNotExist()
        rule.onNodeWithTag("settings_import_driver_btn").performScrollTo().assertIsDisplayed()

        rule.runOnIdle { view.value = 1 }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_advanced_runtime_toggle").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("detail_gpu_hint_auto").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_get_turnip_btn").assertDoesNotExist()
        rule.onNodeWithTag("detail_gpu_hint_auto_turnip").assertDoesNotExist()
    }

    @Test
    fun snapdragonArm64TurnipCardLifecycleAndRemoveConfirmationAt360dp() {
        val turnipHolder = mutableStateOf(TurnipRuntimeUiState())
        var downloadCalls = 0
        var cancelCalls = 0
        var checkUpdateCalls = 0
        var removeCalls = 0

        setNarrowContent {
            GraphicsDriversSettingsScreen(
                state = AegisUiState(daemonConnected = true),
                onBack = {},
                turnipState = turnipHolder.value,
                supportsOfficialTurnip = true,
                onDownloadTurnip = { downloadCalls++ },
                onCancelTurnip = { cancelCalls++ },
                onCheckTurnipUpdate = { checkUpdateCalls++ },
                onRemoveTurnip = { removeCalls++ },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // 1. Not installed -> Download & Enable + default custom-driver empty subtitle
        assertWithinViewportWidth("official_turnip_card", rootBounds)
        assertWithinViewportWidth("official_turnip_status_pill", rootBounds)
        rule.onNodeWithTag("official_turnip_status_pill").assertTextContains("Not installed", substring = true)
        rule.onNodeWithTag("settings_custom_drivers_empty_note").performScrollTo()
            .assertTextContains("No custom drivers installed", substring = true)
        assertWithinViewportWidth("turnip_download_btn", rootBounds)
        rule.onNodeWithTag("turnip_download_btn").performClick()
        assertEquals(1, downloadCalls)

        // 2. Downloading (determinate 45%) -> progress + Cancel button
        rule.runOnIdle {
            turnipHolder.value = TurnipRuntimeUiState(
                phase = TurnipRuntimePhase.DOWNLOADING,
                progress = 0.45f,
                bytesRead = 3_145_728L,
                totalBytes = 7_340_032L,
            )
        }
        rule.waitForIdle()
        assertWithinViewportWidth("official_turnip_progress", rootBounds)
        assertWithinViewportWidth("turnip_cancel_btn", rootBounds)
        rule.onNodeWithTag("turnip_cancel_btn").performClick()
        assertEquals(1, cancelCalls)

        // 3. Verifying -> progress shown, Cancel hidden
        rule.runOnIdle {
            turnipHolder.value = TurnipRuntimeUiState(phase = TurnipRuntimePhase.VERIFYING)
        }
        rule.waitForIdle()
        assertWithinViewportWidth("official_turnip_progress", rootBounds)
        rule.onNodeWithTag("turnip_cancel_btn").assertDoesNotExist()

        // 4. Installed (up-to-date) -> Check for updates + Remove confirmation
        rule.runOnIdle {
            turnipHolder.value = TurnipRuntimeUiState(
                installed = true,
                installedVersion = "26.3.3-r1",
                mesaVersion = "26.3.3",
                installedBytes = 7_340_032L,
                upToDateChecked = true,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("official_turnip_status_pill").assertTextContains("v26.3.3-r1", substring = true)
        rule.onNodeWithTag("settings_custom_drivers_empty_note").performScrollTo()
            .assertTextContains("Official Adreno Turnip (v26.3.3-r1) hardware acceleration is active", substring = true)
        assertWithinViewportWidth("official_turnip_meta", rootBounds)
        assertWithinViewportWidth("official_turnip_up_to_date", rootBounds)
        assertWithinViewportWidth("turnip_update_btn", rootBounds)
        assertWithinViewportWidth("turnip_remove_btn", rootBounds)
        rule.onNodeWithTag("turnip_update_btn").performClick()
        assertEquals(1, checkUpdateCalls)

        // Remove requires DangerConfirmDialog confirmation
        rule.onNodeWithTag("turnip_remove_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("remove_official_turnip_dialog").assertIsDisplayed()
        rule.onNodeWithTag("remove_official_turnip_cancel").performClick()
        assertEquals(0, removeCalls)

        rule.onNodeWithTag("turnip_remove_btn").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("remove_official_turnip_confirm").performClick()
        assertEquals(1, removeCalls)

        // 5. Update available -> Update button invokes download callback
        rule.runOnIdle {
            turnipHolder.value = TurnipRuntimeUiState(
                installed = true,
                installedVersion = "26.3.3-r1",
                mesaVersion = "26.3.3",
                installedBytes = 7_340_032L,
                availableVersion = "26.4.0-r1",
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("official_turnip_status_pill").assertTextContains("Update available", substring = true)
        assertWithinViewportWidth("turnip_update_btn", rootBounds)
        rule.onNodeWithTag("turnip_update_btn").assertTextContains("v26.4.0-r1", substring = true).performClick()
        assertEquals(2, downloadCalls)

        // 6. Inline error state -> visible without modal
        rule.runOnIdle {
            turnipHolder.value = TurnipRuntimeUiState(
                errorMessage = "SHA-256 verification failed",
            )
        }
        rule.waitForIdle()
        assertWithinViewportWidth("official_turnip_error", rootBounds)
        rule.onNodeWithTag("official_turnip_error").assertTextContains("SHA-256 verification failed", substring = true)
    }

    @Test
    fun instanceDetailGpuSectionShowsGetTurnipCtaAndInstalledVersionHint() {
        val cfgHolder = mutableStateOf(
            InstanceConfig(id = 1, name = "ubuntu-dev", distro = "Ubuntu 24.04", sizeGb = 16, gpuMode = "auto"),
        )
        val turnipVerHolder = mutableStateOf<String?>(null)
        var openDriversCalls = 0

        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            InstanceDetailScreen(
                cfg = cfgHolder.value,
                live = null,
                driverProfiles = emptyList(),
                daemonConnected = true,
                busy = false,
                onBack = {},
                onSetGpuMode = {}, onSetDriverProfile = {}, onSetSudoPolicy = {}, onCopySudoToken = {},
                onSetPowerProfile = {}, onToggleAutoStart = {}, onToggleOciCtl = {},
                onCreateCheckpoint = {}, onRollbackCheckpoint = {}, onCommitCheckpoint = {},
                onSendSafFile = {}, onTrim = {}, onExportBackup = {}, onDelete = {},
                supportsOfficialTurnip = true,
                officialTurnipVersion = turnipVerHolder.value,
                onOpenGraphicsDrivers = { openDriversCalls++ },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // Expand collapsed Advanced Hardware & Permissions card
        rule.onNodeWithTag("detail_advanced_runtime_toggle").performScrollTo().performClick()
        rule.waitForIdle()

        // Auto + not installed -> shows auto hint + Get Adreno Turnip CTA
        rule.onNodeWithTag("detail_gpu_hint_auto").performScrollTo().assertIsDisplayed()
        assertWithinViewportWidth("detail_get_turnip_btn", rootBounds)
        rule.onNodeWithTag("detail_get_turnip_btn").performClick()
        assertEquals(1, openDriversCalls)

        // Auto + installed -> shows official version hint and hides CTA
        rule.runOnIdle { turnipVerHolder.value = "26.3.3-r1" }
        rule.waitForIdle()
        assertWithinViewportWidth("detail_gpu_hint_auto_turnip", rootBounds)
        rule.onNodeWithTag("detail_gpu_hint_auto_turnip").assertTextContains("v26.3.3-r1", substring = true)
        rule.onNodeWithTag("detail_get_turnip_btn").assertDoesNotExist()

        // Explicit track1_adreno_turnip + empty driverProfile + not installed -> missing hint + CTA
        rule.runOnIdle {
            turnipVerHolder.value = null
            cfgHolder.value = cfgHolder.value.copy(gpuMode = "track1_adreno_turnip", driverProfile = "")
        }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_gpu_hint_turnip_missing").performScrollTo().assertIsDisplayed()
        assertWithinViewportWidth("detail_get_turnip_btn", rootBounds)
        rule.onNodeWithTag("detail_get_turnip_btn").performClick()
        assertEquals(2, openDriversCalls)

        // Explicit track1_adreno_turnip + installed official Turnip -> hides missing warning and CTA
        rule.runOnIdle { turnipVerHolder.value = "26.3.3-r1" }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_gpu_hint_turnip_missing").assertDoesNotExist()
        rule.onNodeWithTag("detail_get_turnip_btn").assertDoesNotExist()

        // Auto + custom driverProfile selected -> suppresses official Turnip hint & Get CTA
        rule.runOnIdle {
            cfgHolder.value = cfgHolder.value.copy(gpuMode = "auto", driverProfile = "custom-mesa")
            turnipVerHolder.value = "26.3.3-r1"
        }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_gpu_hint_auto_turnip").assertDoesNotExist()
        rule.onNodeWithTag("detail_get_turnip_btn").assertDoesNotExist()

        rule.runOnIdle { turnipVerHolder.value = null }
        rule.waitForIdle()
        rule.onNodeWithTag("detail_get_turnip_btn").assertDoesNotExist()
    }

    @Test
    fun settingsTabGraphicsRowShowsTurnipTrailingBadgeOnlyWhenSupportedAndInstalled() {
        val supported = mutableStateOf(true)
        setNarrowContent {
            SettingsTab(
                state = AegisUiState(daemonConnected = true),
                turnipInstalled = true,
                supportsOfficialTurnip = supported.value,
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("settings_row_graphics_drivers", rootBounds)
        rule.onNodeWithTag("settings_row_graphics_drivers").assertTextContains("Turnip", substring = true)

        rule.runOnIdle { supported.value = false }
        rule.waitForIdle()
        rule.onNodeWithText("Turnip").assertDoesNotExist()
    }

    @Test
    fun customDriverSlotShowsVersionlessTurnipCopyWhenVersionBlankAndHidesWhenCustomImported() {
        val turnipHolder = mutableStateOf(TurnipRuntimeUiState(installed = true, installedVersion = ""))
        val profilesHolder = mutableStateOf(emptyList<String>())
        setNarrowContent {
            GraphicsDriversSettingsScreen(
                state = AegisUiState(daemonConnected = true, driverProfiles = profilesHolder.value),
                onBack = {},
                turnipState = turnipHolder.value,
                supportsOfficialTurnip = true,
            )
        }

        rule.onNodeWithTag("settings_custom_drivers_empty_note").performScrollTo()
            .assertTextContains("Official Adreno Turnip hardware acceleration is active", substring = true)

        rule.runOnIdle { profilesHolder.value = listOf("custom_turnip.so") }
        rule.waitForIdle()
        rule.onNodeWithTag("settings_custom_drivers_empty_note").assertDoesNotExist()
    }

    @Test
    fun powerSettingsScreenBatteryOptimizationCardAndSettingsFallbackAt360dp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.getSystemService(PowerManager::class.java)
        Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, false)

        setNarrowContent {
            PowerSettingsScreen(
                state = AegisUiState(daemonConnected = true),
                onBack = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("settings_battery_opt_card", rootBounds)
        assertWithinViewportWidth("settings_battery_opt_status", rootBounds)
        rule.onNodeWithTag("settings_battery_opt_status").assertTextContains("Restricted", substring = true)
        assertWithinViewportWidth("settings_battery_opt_btn", rootBounds)
        rule.onNodeWithTag("settings_battery_opt_btn").assertTextContains("Allow Unrestricted", substring = true)

        // Primary intent opens ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        val startedActions = mutableListOf<String?>()
        val okCtx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                startedActions.add(intent.action)
            }
        }
        openBatteryOptimizationSettings(okCtx)
        assertEquals(listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), startedActions)

        // When primary settings activity is missing, safely falls back to ACTION_APPLICATION_DETAILS_SETTINGS
        startedActions.clear()
        val fallbackCtx = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                startedActions.add(intent.action)
                if (intent.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                    throw ActivityNotFoundException("missing battery optimization screen")
                }
            }
        }
        openBatteryOptimizationSettings(fallbackCtx)
        assertEquals(
            listOf(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            startedActions,
        )
    }
}
