package io.github.beingnoability.aegisbox.ui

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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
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
import io.github.beingnoability.aegisbox.ui.settings.SettingsAboutSection
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class SettingsUpdateUiTest {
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
    fun settingsTabNeverAutoTriggersCheckAndInvokesCallbackOnManualTap() {
        var checkCalls = 0
        setNarrowContent {
            SettingsTab(
                state = AegisUiState(daemonConnected = true),
                onSetVpnProxyMode = {},
                onSetScreenOffFreezeDelay = {},
                onToggleBootAutoStart = {},
                onResetBootBreaker = {},
                onImportDriver = {},
                onDeleteDriver = {},
                onOpenRegistries = {},
                onOpenDiagnostics = {},
                onTracelessUninstall = {},
                updateState = AppUpdateUiState.Idle,
                onCheckForUpdates = { checkCalls++ },
                onOpenReleasePage = {},
            )
        }

        rule.waitForIdle()
        assertEquals("Update check must never trigger automatically before user tap", 0, checkCalls)

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("settings_check_updates_btn", rootBounds)
        assertWithinViewportWidth("settings_update_privacy_note", rootBounds)
        assertEquals("Scrolling About section into view must not trigger check", 0, checkCalls)

        rule.onNodeWithTag("settings_check_updates_btn").assertIsEnabled().performClick()
        assertEquals(1, checkCalls)
    }

    @Test
    fun allUpdateStatesRenderCleanlyWithoutClippingAt360dp130PercentFont() {
        val stateHolder = mutableStateOf<AppUpdateUiState>(AppUpdateUiState.Idle)
        var checkCalls = 0
        val openedUrls = mutableListOf<String>()
        val releaseUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.2.0"

        setNarrowContent {
            SettingsTab(
                state = AegisUiState(daemonConnected = true),
                onSetVpnProxyMode = {},
                onSetScreenOffFreezeDelay = {},
                onToggleBootAutoStart = {},
                onResetBootBreaker = {},
                onImportDriver = {},
                onDeleteDriver = {},
                onOpenRegistries = {},
                onOpenDiagnostics = {},
                onTracelessUninstall = {},
                updateState = stateHolder.value,
                onCheckForUpdates = { checkCalls++ },
                onOpenReleasePage = { openedUrls.add(it) },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // 1. Idle
        assertWithinViewportWidth("settings_check_updates_btn", rootBounds)
        rule.onNodeWithTag("settings_check_updates_btn").assertIsEnabled().assertTextContains("Check for Updates")
        rule.onNodeWithTag("settings_open_release_btn").assertDoesNotExist()
        rule.onNodeWithTag("settings_update_status_up_to_date").assertDoesNotExist()
        rule.onNodeWithTag("settings_update_status_error").assertDoesNotExist()
        assertEquals(0, checkCalls)

        // 2. Checking (button disabled & displays checking text)
        rule.runOnIdle { stateHolder.value = AppUpdateUiState.Checking }
        rule.waitForIdle()
        assertWithinViewportWidth("settings_check_updates_btn", rootBounds)
        rule.onNodeWithTag("settings_check_updates_btn")
            .assertIsNotEnabled()
            .assertTextContains("Checking GitHub Releases…")

        // 3. UpToDate
        rule.runOnIdle { stateHolder.value = AppUpdateUiState.UpToDate("1.1.4", "1.1.4") }
        rule.waitForIdle()
        assertWithinViewportWidth("settings_update_status_up_to_date", rootBounds)
        rule.onNodeWithText("Up to date (v1.1.4)").assertIsDisplayed()
        rule.onNodeWithTag("settings_open_release_btn").assertDoesNotExist()
        rule.onNodeWithTag("settings_check_updates_btn").assertIsEnabled()

        // 4. UpdateAvailable (tapping Open Release Page emits exact URL)
        rule.runOnIdle { stateHolder.value = AppUpdateUiState.UpdateAvailable("1.1.4", "1.2.0", releaseUrl) }
        rule.waitForIdle()
        assertWithinViewportWidth("settings_update_status_available", rootBounds)
        assertWithinViewportWidth("settings_open_release_btn", rootBounds)
        rule.onNodeWithText("New version v1.2.0 available").assertIsDisplayed()
        rule.onNodeWithTag("settings_open_release_btn")
            .assertTextContains("Open Release Page")
            .performClick()
        assertEquals(listOf(releaseUrl), openedUrls)

        // 5. Error
        rule.runOnIdle { stateHolder.value = AppUpdateUiState.Error("Network unavailable") }
        rule.waitForIdle()
        assertWithinViewportWidth("settings_update_status_error", rootBounds)
        rule.onNodeWithText("Update check failed: Network unavailable").assertIsDisplayed()
        rule.onNodeWithTag("settings_open_release_btn").assertDoesNotExist()
    }

    @Test
    fun lightThemeAboutSectionFitsInside360dpAt130PercentFont() {
        val openedUrls = mutableListOf<String>()
        val releaseUrl = "https://github.com/BeingNoAbility/AegisBox/releases/tag/v1.3.0"
        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            SettingsAboutSection(
                updateState = AppUpdateUiState.UpdateAvailable("1.1.4-debug", "1.3.0", releaseUrl),
                onCheckForUpdates = {},
                onOpenReleasePage = { openedUrls.add(it) },
                versionName = "1.1.4-debug",
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        for (tag in listOf(
            "settings_about_section",
            "settings_check_updates_btn",
            "settings_update_status_available",
            "settings_open_release_btn",
            "settings_update_privacy_note",
        )) {
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} clipped past ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
        rule.onNodeWithText("v1.1.4-debug").assertIsDisplayed()
        rule.onNodeWithTag("settings_open_release_btn").performClick()
        assertEquals(listOf(releaseUrl), openedUrls)
    }
}
