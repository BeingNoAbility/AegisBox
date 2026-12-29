package io.github.beingnoability.aegisbox.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.ui.components.DiskCapacitySelector
import io.github.beingnoability.aegisbox.ui.components.DiskUsageMeter
import io.github.beingnoability.aegisbox.ui.components.ResizeDiskDialog
import io.github.beingnoability.aegisbox.ui.linux.LinuxInstanceCard
import io.github.beingnoability.aegisbox.ui.oci.CreateVolumeDialog
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiskCapacityComponentsUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun customOutOfRangeBlocksSubmitUntilValidOrPresetSelected() {
        var latestValid = true
        var latestSize = 32
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                var sizeGb by remember { mutableIntStateOf(32) }
                DiskCapacitySelector(
                    sizeGb = sizeGb,
                    minGb = 2,
                    safeMaxGb = 120,
                    hostAvailBytes = 140L * DiskStorageStats.GIB,
                    presets = listOf(16, 32, 64),
                    onSelectGb = {
                        sizeGb = it
                        latestSize = it
                    },
                    onValidityChanged = { latestValid = it },
                    testTagPrefix = "cap_ut",
                )
            }
        }

        rule.waitForIdle()
        assertTrue(latestValid)

        // Expand custom, type "500" (> safeMaxGb 120) -> must mark invalid and block parent submit!
        rule.onNodeWithTag("cap_ut_custom_chip").performClick()
        rule.onNodeWithTag("cap_ut_custom_input").performTextClearance()
        rule.onNodeWithTag("cap_ut_custom_input").performTextInput("500")
        rule.waitForIdle()
        assertFalse("Out-of-range custom input must mark selector invalid", latestValid)

        // Enter valid custom value "96" -> valid again and updates sizeGb
        rule.onNodeWithTag("cap_ut_custom_input").performTextClearance()
        rule.onNodeWithTag("cap_ut_custom_input").performTextInput("96")
        rule.waitForIdle()
        assertTrue(latestValid)
        assertEquals(96, latestSize)

        // Empty custom input -> invalid; clicking preset chip restores valid + preset size
        rule.onNodeWithTag("cap_ut_custom_input").performTextClearance()
        rule.waitForIdle()
        assertFalse(latestValid)

        rule.onNodeWithTag("cap_ut_preset_16").performClick()
        rule.waitForIdle()
        assertTrue(latestValid)
        assertEquals(16, latestSize)
    }

    @Test
    fun createVolumeDialogDisablesConfirmWhenCustomCapacityOutOfRange() {
        var created: Pair<String, Int>? = null
        val host = HostStorageSnapshot(
            totalBytes = 256L * DiskStorageStats.GIB,
            availBytes = 140L * DiskStorageStats.GIB,
            reserveBytes = 25L * DiskStorageStats.GIB,
            safeMaxLinuxGb = 115,
            safeMaxVolumeGb = 115,
            safeMaxOciRootfsGb = 64,
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                CreateVolumeDialog(
                    onDismiss = {},
                    onCreate = { n, g -> created = n to g },
                    hostStorage = host,
                )
            }
        }

        rule.onNodeWithTag("create_volume_confirm_btn").assertIsEnabled()
        rule.onNodeWithTag("vol_disk_custom_chip").performClick()
        rule.onNodeWithTag("vol_disk_custom_input").performTextReplacement("999")
        rule.onNodeWithTag("create_volume_confirm_btn").assertIsNotEnabled()

        rule.onNodeWithTag("vol_disk_custom_input").performTextReplacement("20")
        rule.onNodeWithTag("create_volume_confirm_btn").assertIsEnabled().performClick()
        assertEquals("data_vol" to 20, created)
    }

    @Test
    fun resizeDiskDialogEnforcesGrowOnlyAndNoHeadroomDisable() {
        var confirmedGb: Int? = null
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ResizeDiskDialog(
                    targetName = "ubuntu-2404",
                    currentGb = 64,
                    safeMaxGb = 64,
                    hostAvailBytes = 80L * DiskStorageStats.GIB,
                    onDismiss = {},
                    onConfirm = { confirmedGb = it },
                )
            }
        }
        rule.onNodeWithTag("resize_disk_confirm").assertIsNotEnabled()
        assertEquals(null, confirmedGb)
    }

    @Test
    fun diskUsageMeterAndLinuxCardShowDualMetricAndStorageGuardState() {
        val cfg = InstanceConfig(
            id = 1,
            name = "alpine-host",
            distro = "Alpine Linux 3.21.3",
            sizeGb = 64,
            imagePath = "/tmp/rootfs.img",
            deltaImagePath = "/tmp/delta.img",
        )
        val liveFrozenByGuard = LiveInstanceStatus(
            id = 1,
            name = "alpine-host",
            state = "Frozen",
            laneAUid = 60001,
            securityTier = "L1Stock515",
            leaderPid = 1234,
            taskCount = 3,
            memoryBytes = 64L * DiskStorageStats.MIB,
            gpuModeActive = "track1_adreno_turnip",
            powerProfile = "balanced",
            diskUsedBytes = 74L * DiskStorageStats.MIB,
            diskLogicalBytes = 64L * DiskStorageStats.GIB,
            storageGuardFrozen = true,
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                androidx.compose.foundation.layout.Column {
                    DiskUsageMeter(
                        allocatedBytes = 58L * DiskStorageStats.GIB,
                        logicalGb = 64,
                        caption = "On-demand storage",
                    )
                    LinuxInstanceCard(
                        cfg = cfg,
                        live = liveFrozenByGuard,
                        daemonConnected = true,
                        busy = false,
                        onStart = {},
                        onStop = {},
                        onDesktop = {},
                        onTerminal = {},
                        onOpenDetails = {},
                        onSendFile = {},
                        onToggleFreeze = {},
                        onDelete = {},
                        diskUsage = DiskUsageInfo(74L * DiskStorageStats.MIB, 64L * DiskStorageStats.GIB),
                    )
                }
            }
        }
        rule.onNodeWithText("Phone space used 58.0 GB", substring = true).assertIsDisplayed()
        rule.onNodeWithText("74 MB / 64 GB used", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Paused by storage guard", substring = true).assertIsDisplayed()
    }
}
