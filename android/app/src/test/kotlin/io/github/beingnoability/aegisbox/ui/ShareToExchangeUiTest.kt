package io.github.beingnoability.aegisbox.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.PendingShareBatch
import io.github.beingnoability.aegisbox.core.SharedExchangeItem
import io.github.beingnoability.aegisbox.ui.linux.ShareToExchangeSheet
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class ShareToExchangeUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun sampleBatch(
        truncatedCount: Int = 0,
        skippedUnsafeCount: Int = 0,
    ): PendingShareBatch = PendingShareBatch(
        items = listOf(
            SharedExchangeItem(
                uri = Uri.parse("content://com.example.docs/1"),
                displayName = "architecture_proposal_very_long_filename_v2026.pdf",
                sizeBytes = 2_048_000L,
            ),
            SharedExchangeItem(
                uri = Uri.parse("content://com.example.docs/2"),
                displayName = "notes.txt",
                sizeBytes = 512L,
            ),
        ),
        truncatedCount = truncatedCount,
        skippedUnsafeCount = skippedUnsafeCount,
    )

    private fun sampleInstances(): List<InstanceConfig> = listOf(
        InstanceConfig(id = 1, name = "ubuntu-workstation-primary", distro = "Ubuntu 24.04", sizeGb = 16),
        InstanceConfig(id = 2, name = "alpine-lab", distro = "Alpine 3.21", sizeGb = 8),
    )

    @Test
    fun runningHosts_neverAutoDeliverAndRequireExplicitSendTapAt360dp130Percent() {
        var deliveredToId: Int? = null
        var dismissed = 0

        rule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                    Box(modifier = Modifier.width(360.dp)) {
                        ShareToExchangeSheet(
                            batch = sampleBatch(),
                            instances = sampleInstances(),
                            runningInstanceIds = setOf(1, 2),
                            frozenInstanceIds = emptySet(),
                            daemonConnected = true,
                            busy = false,
                            onSendToInstance = { deliveredToId = it },
                            onConnectDaemon = {},
                            onStartInstance = {},
                            onResumeInstance = {},
                            onDismiss = { dismissed++ },
                        )
                    }
                }
            }
        }

        rule.waitForIdle()
        assertNull("Sheet must NEVER auto-deliver on composition", deliveredToId)

        val titleBounds = rule.onNodeWithTag("share_sheet_title").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Title right ${titleBounds.right} must fit within 360dp", titleBounds.right <= 361.dp)

        // Switching target host radio selection must still NOT auto-deliver
        rule.onNodeWithTag("share_sheet_host_2").performScrollTo().performClick()
        rule.waitForIdle()
        assertNull("Selecting radio host must NOT trigger delivery", deliveredToId)

        val sendBtn = rule.onNodeWithTag("share_sheet_send_btn").performScrollTo().assertIsDisplayed().assertIsEnabled()
        val sendBounds = sendBtn.getUnclippedBoundsInRoot()
        assertTrue("Send button right ${sendBounds.right} must fit within 360dp", sendBounds.right <= 361.dp)
        sendBtn.assertTextContains("alpine-lab", substring = true)
        sendBtn.performClick()

        assertEquals(2, deliveredToId)
        assertEquals(0, dismissed)
    }

    @Test
    fun warningsDisplayedWhenBatchHasTruncatedOrBlockedUris() {
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ShareToExchangeSheet(
                    batch = sampleBatch(truncatedCount = 3, skippedUnsafeCount = 2),
                    instances = sampleInstances(),
                    runningInstanceIds = setOf(1),
                    frozenInstanceIds = emptySet(),
                    daemonConnected = true,
                    busy = false,
                    onSendToInstance = {},
                    onConnectDaemon = {},
                    onStartInstance = {},
                    onResumeInstance = {},
                    onDismiss = {},
                )
            }
        }

        rule.onNodeWithTag("share_sheet_warning_truncated")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("3", substring = true)
        rule.onNodeWithTag("share_sheet_warning_skipped")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("2", substring = true)
    }

    @Test
    fun offlineDaemon_showsInPlaceConnectWithoutDismissingSheet() {
        var connectClicks = 0
        var dismissed = 0

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ShareToExchangeSheet(
                    batch = sampleBatch(),
                    instances = sampleInstances(),
                    runningInstanceIds = emptySet(),
                    frozenInstanceIds = emptySet(),
                    daemonConnected = false,
                    busy = false,
                    onSendToInstance = {},
                    onConnectDaemon = { connectClicks++ },
                    onStartInstance = {},
                    onResumeInstance = {},
                    onDismiss = { dismissed++ },
                )
            }
        }

        rule.onNodeWithTag("share_sheet_connect_hint").assertIsDisplayed()
        rule.onNodeWithTag("share_sheet_send_btn").assertDoesNotExist()
        rule.onNodeWithTag("share_sheet_connect_btn").performScrollTo().assertIsDisplayed().performClick()

        assertEquals(1, connectClicks)
        assertEquals(0, dismissed)
    }

    @Test
    fun stoppedAndFrozenHosts_showInPlaceStartAndResumeWithoutDismissingSheet() {
        var startedId: Int? = null
        var resumedId: Int? = null
        var dismissed = 0

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                ShareToExchangeSheet(
                    batch = sampleBatch(),
                    instances = sampleInstances(),
                    runningInstanceIds = setOf(2),
                    frozenInstanceIds = setOf(2),
                    daemonConnected = true,
                    busy = false,
                    onSendToInstance = {},
                    onConnectDaemon = {},
                    onStartInstance = { startedId = it },
                    onResumeInstance = { resumedId = it },
                    onDismiss = { dismissed++ },
                )
            }
        }

        rule.onNodeWithTag("share_sheet_no_running_hosts").assertIsDisplayed()
        rule.onNodeWithTag("share_sheet_send_btn").assertDoesNotExist()

        rule.onNodeWithTag("share_sheet_start_1").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("share_sheet_resume_2").performScrollTo().assertIsDisplayed().performClick()

        assertEquals(1, startedId)
        assertEquals(2, resumedId)
        assertEquals(0, dismissed)
    }

    @Test
    fun noCreatedHosts_showsEmptyHostsHintAndNoSendButton() {
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ShareToExchangeSheet(
                    batch = sampleBatch(),
                    instances = emptyList(),
                    runningInstanceIds = emptySet(),
                    frozenInstanceIds = emptySet(),
                    daemonConnected = true,
                    busy = false,
                    onSendToInstance = {},
                    onConnectDaemon = {},
                    onStartInstance = {},
                    onResumeInstance = {},
                    onDismiss = {},
                )
            }
        }

        rule.onNodeWithTag("share_sheet_no_hosts").assertIsDisplayed()
        rule.onNodeWithTag("share_sheet_send_btn").assertDoesNotExist()
        rule.onNodeWithTag("share_sheet_cancel_btn").performScrollTo().assertIsDisplayed()
    }
}
