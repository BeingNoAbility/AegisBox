package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.MirrorProbeResult
import io.github.beingnoability.aegisbox.ui.linux.DistroMirrorPickerSheet
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.settings.RegistrySettingsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DistroMirrorUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun instanceDetail_showsMirrorRowForFirstPartyDistroAndHidesForSafCustom() {
        val ubuntuCfg = InstanceConfig(
            id = 1,
            name = "ubu",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 16,
            distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                InstanceDetailScreen(
                    cfg = ubuntuCfg,
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {},
                    onSetDriverProfile = {},
                    onSetSudoPolicy = {},
                    onCopySudoToken = {},
                    onSetPowerProfile = {},
                    onToggleAutoStart = {},
                    onToggleOciCtl = {},
                    onCreateCheckpoint = {},
                    onRollbackCheckpoint = {},
                    onCommitCheckpoint = {},
                    onSendSafFile = {},
                    onTrim = {},
                    onExportBackup = {},
                    onDelete = {},
                )
            }
        }
        rule.onNodeWithTag("detail_mirror_row").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun instanceDetail_hidesMirrorRowForCustomSafRootfs() {
        val customCfg = InstanceConfig(
            id = 2,
            name = "custom",
            distro = "SAF Custom Rootfs",
            sizeGb = 16,
            distroId = "",
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                InstanceDetailScreen(
                    cfg = customCfg,
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {},
                    onSetDriverProfile = {},
                    onSetSudoPolicy = {},
                    onCopySudoToken = {},
                    onSetPowerProfile = {},
                    onToggleAutoStart = {},
                    onToggleOciCtl = {},
                    onCreateCheckpoint = {},
                    onRollbackCheckpoint = {},
                    onCommitCheckpoint = {},
                    onSendSafFile = {},
                    onTrim = {},
                    onExportBackup = {},
                    onDelete = {},
                )
            }
        }
        rule.onNodeWithTag("detail_mirror_row").assertDoesNotExist()
    }

    @Test
    fun pickerSheet_displaysSpeedMetricsAppliesFastestAndValidatesCustomUrl() {
        var selectedId = ""
        var selectedCustom = ""
        val speedState = DistroMirrorSpeedUiState(
            scopeKey = DistroMirrorCatalog.DISTRO_UBUNTU,
            testing = false,
            results = mapOf(
                "aliyun" to MirrorProbeResult("aliyun", "https://mirrors.aliyun.com", true, ttfbMs = 24, throughputMBps = 18.5, scoreMs = 290.0),
                "tuna" to MirrorProbeResult("tuna", "https://mirrors.tuna.tsinghua.edu.cn", true, ttfbMs = 52, throughputMBps = 0.025, scoreMs = 4500.0),
            ),
            rankedIds = listOf("aliyun", "tuna", "official"),
            fastestId = "aliyun",
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                DistroMirrorPickerSheet(
                    distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
                    arch = "aarch64",
                    selectedMirrorId = "",
                    speedState = speedState,
                    onLoadCached = {},
                    onRunSpeedTest = {},
                    onCancelSpeedTest = {},
                    onSelectMirror = { id, custom ->
                        selectedId = id
                        selectedCustom = custom
                    },
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("mirror_speed_test_btn").assertIsDisplayed()
        rule.onNodeWithTag("mirror_use_fastest_btn").assertIsDisplayed()
        rule.onNodeWithText("24 ms · 18.5 MB/s").assertIsDisplayed()
        rule.onNodeWithText("52 ms · 25 KB/s").assertIsDisplayed()

        // Invalid custom HTTP URL shows validation error without selecting
        rule.onNodeWithTag("mirror_custom_url_input").performScrollTo().performTextInput("http://insecure.local/ubuntu")
        rule.onNodeWithTag("mirror_custom_apply_btn").performScrollTo().performClick()
        assertEquals("", selectedId)
        assertEquals("", selectedCustom)

        // Clicking Apply Fastest selects aliyun
        rule.onNodeWithTag("mirror_use_fastest_btn").performScrollTo().performClick()
        assertEquals("aliyun", selectedId)
    }

    @Test
    fun registrySettingsScreen_showsDefaultDistroMirrorCard() {
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                RegistrySettingsScreen(
                    mirrors = emptyList(),
                    creds = emptyList(),
                    defaultDistroMirrorId = "tuna",
                    onBack = {},
                    onSaveMirrors = {},
                    onSaveCred = { _, _, _ -> },
                    onDeleteCred = {},
                )
            }
        }
        rule.onNodeWithTag("settings_default_distro_mirror_value").assertIsDisplayed()
        rule.onNodeWithTag("settings_default_distro_mirror_btn").assertIsDisplayed()
    }

    @Test
    fun narrowScreen_130PercentFont_rendersMirrorPickerAndSettingsWithoutClipping() {
        val speedState = DistroMirrorSpeedUiState(
            scopeKey = DistroMirrorCatalog.DISTRO_UBUNTU,
            testing = false,
            results = mapOf(
                "berkeley_ocf" to MirrorProbeResult(
                    "berkeley_ocf",
                    "https://mirrors.ocf.berkeley.edu",
                    true,
                    ttfbMs = 148,
                    throughputMBps = 14.2,
                    scoreMs = 499.0,
                ),
            ),
            rankedIds = listOf("berkeley_ocf", "official"),
            fastestId = "berkeley_ocf",
        )
        rule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f)
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                    Box(modifier = Modifier.width(360.dp)) {
                        RegistrySettingsScreen(
                            mirrors = emptyList(),
                            creds = emptyList(),
                            defaultDistroMirrorId = "berkeley_ocf",
                            onBack = {},
                            onSaveMirrors = {},
                            onSaveCred = { _, _, _ -> },
                            onDeleteCred = {},
                        )
                        DistroMirrorPickerSheet(
                            distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
                            arch = "aarch64",
                            selectedMirrorId = DistroMirrorCatalog.ID_CUSTOM,
                            customMirrorUrl = "https://192.168.1.50/ubuntu",
                            speedState = speedState,
                            onLoadCached = {},
                            onRunSpeedTest = {},
                            onCancelSpeedTest = {},
                            onSelectMirror = { _, _ -> },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag("mirror_speed_test_btn").assertIsDisplayed()
        rule.onNodeWithTag("mirror_use_fastest_btn").assertIsDisplayed()
        rule.onNodeWithTag("mirror_opt_berkeley_ocf").assertIsDisplayed()
        rule.onNodeWithText("148 ms · 14.2 MB/s").assertIsDisplayed()
        rule.onNodeWithTag("mirror_custom_apply_btn").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun instanceDetail_advancedRuntimeStartsCollapsedAndHidesEmptyExternalDriver() {
        var ociCtlToggled = 0
        val cfg = InstanceConfig(
            id = 1,
            name = "ubu",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 16,
            distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
            gpuMode = "auto",
            sudoPolicy = "passwordless",
            driverProfile = "",
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                InstanceDetailScreen(
                    cfg = cfg,
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {},
                    onSetDriverProfile = {},
                    onSetSudoPolicy = {},
                    onCopySudoToken = {},
                    onSetPowerProfile = {},
                    onToggleAutoStart = {},
                    onToggleOciCtl = { ociCtlToggled++ },
                    onCreateCheckpoint = {},
                    onRollbackCheckpoint = {},
                    onCommitCheckpoint = {},
                    onSendSafFile = {},
                    onTrim = {},
                    onExportBackup = {},
                    onDelete = {},
                )
            }
        }

        // Advanced runtime card starts collapsed with live summary; internals stay hidden
        rule.onNodeWithTag("detail_advanced_runtime_card").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_advanced_runtime_summary", useUnmergedTree = true)
            .assertTextContains("GPU: Auto · sudo: Passwordless")
        rule.onNodeWithTag("detail_gpu_mode_section").assertDoesNotExist()
        rule.onNodeWithTag("detail_driver_profile_section").assertDoesNotExist()
        rule.onNodeWithTag("detail_sudo_policy_section").assertDoesNotExist()
        rule.onNodeWithTag("detail_oci_ctl_row").assertDoesNotExist()

        // Storage card separates File Exchange and Virtual Disk & Backup sub-rows
        rule.onNodeWithTag("detail_storage_exchange_label").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_export_exchange_btn").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_storage_disk_label").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_resize_btn").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_trim_btn").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_export_btn").performScrollTo().assertIsDisplayed()

        // Expanding reveals GPU/sudo/oci-ctl, while External Driver stays hidden when empty
        rule.onNodeWithTag("detail_advanced_runtime_toggle").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("detail_gpu_mode_section").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_sudo_policy_section").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_sudo_passwordless_hint").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_driver_profile_section").assertDoesNotExist()

        // Enabling oci-ctl still opens safety confirmation dialog
        rule.onNodeWithTag("detail_oci_ctl_toggle").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("confirm_oci_ctl_dialog").assertIsDisplayed()
        rule.onNodeWithTag("confirm_oci_ctl_confirm").performClick()
        assertEquals(1, ociCtlToggled)
    }

    @Test
    fun instanceDetail_advancedRuntimeShowsExternalDriverWhenProfilesNonEmpty() {
        var selectedDriver = ""
        var copiedToken = 0
        val cfg = InstanceConfig(
            id = 2,
            name = "ubu-turnip",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 16,
            distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
            gpuMode = "track1_adreno_turnip",
            sudoPolicy = "require_token",
            driverProfile = "",
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                InstanceDetailScreen(
                    cfg = cfg,
                    live = null,
                    driverProfiles = listOf("turnip_25.1"),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {},
                    onSetDriverProfile = { selectedDriver = it },
                    onSetSudoPolicy = {},
                    onCopySudoToken = { copiedToken++ },
                    onSetPowerProfile = {},
                    onToggleAutoStart = {},
                    onToggleOciCtl = {},
                    onCreateCheckpoint = {},
                    onRollbackCheckpoint = {},
                    onCommitCheckpoint = {},
                    onSendSafFile = {},
                    onTrim = {},
                    onExportBackup = {},
                    onDelete = {},
                )
            }
        }

        rule.onNodeWithTag("detail_advanced_runtime_toggle").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("detail_advanced_runtime_summary", useUnmergedTree = true)
            .assertTextContains("GPU: Adreno Turnip · sudo: Token Required")
        rule.onNodeWithTag("detail_advanced_runtime_toggle").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("detail_driver_profile_section").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("turnip_25.1").performScrollTo().performClick()
        assertEquals("turnip_25.1", selectedDriver)

        rule.onNodeWithTag("detail_copy_sudo_token_btn").performScrollTo().performClick()
        assertEquals(1, copiedToken)
    }
}
