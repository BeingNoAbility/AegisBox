package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.ui.settings.DesktopDisplaySettingsCard
import io.github.beingnoability.aegisbox.ui.settings.DesktopDisplaySettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.GraphicsDriversSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.InputSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.PowerSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.RegistrySettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopControlPanel
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudActionId
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.needsAxisFlip
import io.github.beingnoability.aegisbox.ui.workspace.shouldDeferSurfaceAttach
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class DesktopDisplaySettingsUiTest {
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

    private fun assertSingleLineNotEllipsized(labelTag: String) {
        val node = rule.onNodeWithTag(labelTag, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val ok = node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for $labelTag", ok && layouts.isNotEmpty())
        val layout = layouts.first()
        assertEquals("$labelTag must stay single-line at 360dp / 1.3x", 1, layout.lineCount)
        assertFalse("$labelTag must not ellipsize at 360dp / 1.3x", layout.isLineEllipsized(0))
    }

    @Test
    fun canvasAndFullscreenOrientationChipsFitWithoutClippingOrTruncationAndInvokeExactIds() {
        val stateHolder = mutableStateOf(AegisUiState())
        val canvasIds = mutableListOf<String>()
        val fullscreenIds = mutableListOf<String>()

        setNarrowContent {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                DesktopDisplaySettingsCard(
                    state = stateHolder.value,
                    onSetDesktopCanvasOrientation = { id ->
                        canvasIds.add(id)
                        stateHolder.value = stateHolder.value.copy(desktopCanvasOrientation = id)
                    },
                    onSetDesktopFullscreenOrientation = { id ->
                        fullscreenIds.add(id)
                        stateHolder.value = stateHolder.value.copy(desktopFullscreenOrientation = id)
                    },
                    onSetDesktopAutoFullscreen = {},
                    onSetDesktopCutoutSafeArea = {},
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        rule.onNodeWithTag("settings_desktop_display_card").assertIsDisplayed()

        rule.onNodeWithTag("settings_canvas_landscape").assertIsSelected()
        rule.onNodeWithTag("settings_canvas_portrait").assertIsNotSelected()
        rule.onNodeWithTag("settings_orientation_landscape").assertIsSelected()
        rule.onNodeWithTag("settings_orientation_auto").assertIsNotSelected()

        val expectedCanvasChips = listOf(
            "settings_canvas_landscape" to DesktopCanvasOrientation.LANDSCAPE.id,
            "settings_canvas_portrait" to DesktopCanvasOrientation.PORTRAIT.id,
            "settings_canvas_window" to DesktopCanvasOrientation.MATCH_WINDOW.id,
        )
        for ((chipTag, id) in expectedCanvasChips) {
            assertWithinViewportWidth(chipTag, rootBounds)
            assertSingleLineNotEllipsized("${chipTag}_label")
            rule.onNodeWithTag(chipTag).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(chipTag).assertIsSelected()
            assertEquals(id, canvasIds.last())
        }
        assertEquals(listOf("landscape", "portrait", "window"), canvasIds)

        val expectedFullscreenChips = listOf(
            "settings_orientation_auto" to DesktopOrientationMode.AUTO.id,
            "settings_orientation_landscape" to DesktopOrientationMode.LANDSCAPE.id,
            "settings_orientation_portrait" to DesktopOrientationMode.PORTRAIT.id,
            "settings_orientation_sensor" to DesktopOrientationMode.SENSOR.id,
        )
        for ((chipTag, id) in expectedFullscreenChips) {
            assertWithinViewportWidth(chipTag, rootBounds)
            assertSingleLineNotEllipsized("${chipTag}_label")
            rule.onNodeWithTag(chipTag).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(chipTag).assertIsSelected()
            assertEquals(id, fullscreenIds.last())
        }
        assertEquals(listOf("auto", "landscape", "portrait", "sensor"), fullscreenIds)
    }

    @Test
    fun autoFullscreenAndCutoutSafeSwitchesDefaultOffAndToggleCallbacks() {
        val stateHolder = mutableStateOf(AegisUiState())
        val autoFullscreenEvents = mutableListOf<Boolean>()
        val cutoutSafeEvents = mutableListOf<Boolean>()

        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                DesktopDisplaySettingsCard(
                    state = stateHolder.value,
                    onSetDesktopCanvasOrientation = {},
                    onSetDesktopFullscreenOrientation = {},
                    onSetDesktopAutoFullscreen = { enabled ->
                        autoFullscreenEvents.add(enabled)
                        stateHolder.value = stateHolder.value.copy(desktopAutoFullscreen = enabled)
                    },
                    onSetDesktopCutoutSafeArea = { enabled ->
                        cutoutSafeEvents.add(enabled)
                        stateHolder.value = stateHolder.value.copy(desktopCutoutSafeArea = enabled)
                    },
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        assertWithinViewportWidth("settings_auto_fullscreen_switch", rootBounds)
        rule.onNodeWithTag("settings_auto_fullscreen_switch").assertIsOff().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_auto_fullscreen_switch").assertIsOn().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_auto_fullscreen_switch").assertIsOff()
        assertEquals(listOf(true, false), autoFullscreenEvents)

        assertWithinViewportWidth("settings_cutout_safe_switch", rootBounds)
        rule.onNodeWithTag("settings_cutout_safe_switch").assertIsOff().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_cutout_safe_switch").assertIsOn()
        assertEquals(listOf(true), cutoutSafeEvents)
    }

    @Test
    fun desktopDisplaySettingsScreenCoversAllThreeCardsQuickActionBoundsAndResetsAt360dp() {
        val stateHolder = mutableStateOf(AegisUiState())
        val resetAnchorMessages = mutableListOf<String>()
        var resetAnchorCalls = 0
        var resetActionsCalls = 0

        setNarrowContent {
            DesktopDisplaySettingsScreen(
                state = stateHolder.value,
                onBack = {},
                onSetDesktopCanvasOrientation = { id ->
                    stateHolder.value = stateHolder.value.copy(desktopCanvasOrientation = id)
                },
                onSetDesktopAspectMode = { id ->
                    stateHolder.value = stateHolder.value.copy(desktopAspectMode = id)
                },
                onSetDesktopDisplayScale = { id ->
                    stateHolder.value = stateHolder.value.copy(desktopDisplayScale = id)
                },
                onSetDesktopCutoutSafeArea = { en ->
                    stateHolder.value = stateHolder.value.copy(desktopCutoutSafeArea = en)
                },
                onSetDesktopFullscreenOrientation = { id ->
                    stateHolder.value = stateHolder.value.copy(desktopFullscreenOrientation = id)
                },
                onSetDesktopAutoFullscreen = { en ->
                    stateHolder.value = stateHolder.value.copy(desktopAutoFullscreen = en)
                },
                onSetDesktopKeepScreenOn = { en ->
                    stateHolder.value = stateHolder.value.copy(desktopKeepScreenOn = en)
                },
                onSetDesktopHudStyle = { id ->
                    stateHolder.value = stateHolder.value.copy(desktopHudStyle = id)
                },
                onToggleDesktopHudQuickAction = { actionId ->
                    val next = DesktopHudPolicy.toggleQuickAction(stateHolder.value.desktopHudQuickActions, actionId)
                    if (next != null) {
                        stateHolder.value = stateHolder.value.copy(desktopHudQuickActions = next)
                    }
                },
                onResetDesktopHudAnchor = { resetAnchorCalls++ },
                onResetDesktopHudQuickActions = {
                    resetActionsCalls++
                    stateHolder.value = stateHolder.value.copy(desktopHudQuickActions = emptyList())
                },
                onShowMessage = { resetAnchorMessages.add(it) },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        // Card A — Canvas, Aspect, conditional Scale, Cutout
        assertWithinViewportWidth("settings_aspect_auto", rootBounds)
        assertWithinViewportWidth("settings_scale_125", rootBounds)
        assertSingleLineNotEllipsized("settings_aspect_auto_label")
        assertSingleLineNotEllipsized("settings_scale_125_label")

        rule.onNodeWithTag("settings_scale_150").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("150", stateHolder.value.desktopDisplayScale)

        // Switching to fixed 720p hides Display Scale; switching back to auto reveals it
        rule.onNodeWithTag("settings_aspect_720p").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_scale_125").assertDoesNotExist()
        rule.onNodeWithTag("settings_aspect_auto").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_scale_150").performScrollTo().assertIsSelected()

        rule.onNodeWithTag("settings_cutout_safe_switch").performScrollTo().assertIsOff().performClick()
        rule.waitForIdle()
        assertTrue(stateHolder.value.desktopCutoutSafeArea)

        // Card B — Fullscreen orientation, Auto-fullscreen, Keep Screen On
        rule.onNodeWithTag("settings_orientation_sensor").performScrollTo().performClick()
        rule.onNodeWithTag("settings_auto_fullscreen_switch").performScrollTo().assertIsOff().performClick()
        rule.onNodeWithTag("settings_keep_screen_on_switch").performScrollTo().assertIsOff().performClick()
        rule.waitForIdle()
        assertEquals("sensor", stateHolder.value.desktopFullscreenOrientation)
        assertTrue(stateHolder.value.desktopAutoFullscreen)
        assertTrue(stateHolder.value.desktopKeepScreenOn)

        // Card C — HUD styles
        for ((tag, expected) in listOf(
            "settings_hud_style_edge_tab" to DesktopHudStyle.EDGE_TAB.id,
            "settings_hud_style_ball" to DesktopHudStyle.BALL.id,
            "settings_hud_style_hidden" to DesktopHudStyle.HIDDEN.id,
        )) {
            assertWithinViewportWidth(tag, rootBounds)
            assertSingleLineNotEllipsized("${tag}_label")
            rule.onNodeWithTag(tag).performClick()
            rule.waitForIdle()
            assertEquals(expected, stateHolder.value.desktopHudStyle)
        }

        // Quick Actions upper bound (6 default -> add 2 -> 8 -> remaining unselected disabled)
        rule.onNodeWithTag("settings_hud_quick_actions_count").performScrollTo().assertTextContains("6 selected", substring = true)
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.CLIPBOARD_SYNC.id}").performScrollTo().performClick()
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.FPS.id}").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_hud_quick_actions_count").performScrollTo().assertTextContains("8 selected", substring = true)
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.SEND_FILE.id}").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.EXPORT_FILE.id}").performScrollTo().assertIsNotEnabled()

        // Lower bound (remove down to 2 -> remaining 2 selected become disabled to prevent < 2)
        for (id in listOf(
            DesktopHudActionId.CLIPBOARD_SYNC.id,
            DesktopHudActionId.FPS.id,
            DesktopHudActionId.PASTE.id,
            DesktopHudActionId.EXTRA_KEYS.id,
            DesktopHudActionId.KEYBOARD.id,
            DesktopHudActionId.INPUT_MODE.id,
        )) {
            rule.onNodeWithTag("settings_hud_action_$id").performScrollTo().performClick()
            rule.waitForIdle()
        }
        rule.onNodeWithTag("settings_hud_quick_actions_count").performScrollTo().assertTextContains("2 selected", substring = true)
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.FULLSCREEN.id}").performScrollTo().assertIsSelected().assertIsNotEnabled()
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.ROTATE.id}").performScrollTo().assertIsSelected().assertIsNotEnabled()
        rule.onNodeWithTag("settings_hud_action_${DesktopHudActionId.SEND_FILE.id}").performScrollTo().assertIsEnabled()

        // Reset buttons fit cleanly inside 360dp / 1.3x and restore defaults
        assertWithinViewportWidth("settings_hud_reset_pos_btn", rootBounds)
        assertWithinViewportWidth("settings_hud_reset_actions_btn", rootBounds)
        rule.onNodeWithTag("settings_hud_reset_pos_btn").performScrollTo().performClick()
        rule.onNodeWithTag("settings_hud_reset_actions_btn").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, resetAnchorCalls)
        assertEquals(1, resetActionsCalls)
        assertEquals(1, resetAnchorMessages.size)
        rule.onNodeWithTag("settings_hud_quick_actions_count").performScrollTo().assertTextContains("6 selected", substring = true)
    }

    @Test
    fun settingsTabFourCardHubShowsLiveSummariesAndInvokesDrillDownCallbacks() {
        val stateHolder = mutableStateOf(
            AegisUiState(
                daemonConnected = true,
                desktopCanvasOrientation = DesktopCanvasOrientation.PORTRAIT.id,
                desktopAspectMode = DesktopAspectMode.FIXED_720P.id,
                desktopDisplayScale = DesktopDisplayScale.COMFORT_125.id,
                desktopHudStyle = DesktopHudStyle.HIDDEN.id,
                desktopInputMode = DesktopInputMode.DIRECT_TOUCH.id,
                desktopTouchSensitivity = 1.5f,
                terminalFontSizeSp = 16,
                screenOffFreezeDelaySec = 300,
                bootAutoStartEnabled = true,
                ociMirrors = listOf("docker.1ms.run"),
                ociRegistryCreds = listOf(RegistryCredSummary("ghcr.io", "dev")),
                driverProfiles = listOf("turnip_v25"),
            ),
        )
        val clicks = mutableListOf<String>()

        setNarrowContent {
            SettingsTab(
                state = stateHolder.value,
                onOpenDesktopDisplay = { clicks.add("desktop_display") },
                onOpenInputSettings = { clicks.add("input") },
                onOpenPowerSettings = { clicks.add("power") },
                onOpenRegistries = { clicks.add("registries") },
                onOpenGraphicsDrivers = { clicks.add("drivers") },
                onOpenDiagnostics = { clicks.add("diagnostics") },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        assertWithinViewportWidth("settings_row_desktop_display", rootBounds)
        rule.onNodeWithTag("settings_row_desktop_display").assertTextContains("Portrait · 720p · Hidden", substring = true)

        assertWithinViewportWidth("settings_row_input_terminal", rootBounds)
        rule.onNodeWithTag("settings_row_input_terminal").assertTextContains("Touch 1.5x · Terminal 16sp", substring = true)

        assertWithinViewportWidth("settings_row_power_boot", rootBounds)
        rule.onNodeWithTag("settings_row_power_boot").assertTextContains("Freeze 5m · Auto-Start On", substring = true)

        assertWithinViewportWidth("settings_row_mirrors_network", rootBounds)
        rule.onNodeWithTag("settings_row_mirrors_network").assertTextContains("2", substring = true)

        assertWithinViewportWidth("settings_row_graphics_drivers", rootBounds)
        rule.onNodeWithTag("settings_row_graphics_drivers").assertTextContains("1", substring = true)

        assertWithinViewportWidth("settings_row_diagnostics", rootBounds)

        // Switching to auto aspect shows scale percentage in summary
        rule.runOnIdle {
            stateHolder.value = stateHolder.value.copy(
                desktopAspectMode = DesktopAspectMode.AUTO_FIT.id,
                desktopHudStyle = DesktopHudStyle.EDGE_TAB.id,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("settings_row_desktop_display").performScrollTo()
            .assertTextContains("Portrait · 125% · Edge Pill", substring = true)

        // Verify all 6 drill-down callbacks wire cleanly
        for (tag in listOf(
            "settings_row_desktop_display",
            "settings_row_input_terminal",
            "settings_row_power_boot",
            "settings_row_mirrors_network",
            "settings_row_graphics_drivers",
            "settings_row_diagnostics",
        )) {
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        assertEquals(
            listOf("desktop_display", "input", "power", "registries", "drivers", "diagnostics"),
            clicks,
        )
    }

    @Test
    fun desktopControlPanelShowsContextHonestRotatePillAndCanvasResolutions() {
        val desktopHolder = mutableStateOf(
            DesktopUiState(
                desktopConnected = true,
                desktopFullscreen = false,
                surfaceViewWidth = 1116,
                surfaceViewHeight = 2000,
                refDisplayLongPx = 2480,
                refDisplayShortPx = 1116,
                aspectMode = DesktopAspectMode.AUTO_FIT.id,
                displayScale = DesktopDisplayScale.COMFORT_125.id,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE.id,
            ),
        )
        var rotateClicks = 0
        var collapseClicks = 0

        setNarrowContent {
            DesktopControlPanel(
                desktop = desktopHolder.value,
                showImeBar = false,
                onToggleFullscreen = {},
                onToggleTouchpad = {},
                onSelectPreset = {},
                onToggleFps = {},
                onToggleIme = {},
                onPasteClipboard = {},
                onToggleExternalMonitor = {},
                onReconnect = {},
                onCollapse = { collapseClicks++ },
                landscapeLocked = desktopHolder.value.desktopFullscreen,
                onToggleRotate = { rotateClicks++ },
            )
        }

        // Windowed mode: Rotate canvas + landscape computed resolution (1984×892); expand Display accordion for scale chips
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().assertIsDisplayed().assertTextContains("Rotate canvas", substring = true)
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("1984×892", substring = true)
        rule.onNodeWithTag("desktop_hud_display_accordion").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_scale_125").performScrollTo().assertTextContains("1984×892", substring = true)
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, rotateClicks)
        assertEquals(1, collapseClicks)

        // Windowed mode + Portrait canvas: Rotate canvas + portrait computed resolution (892×1984)
        rule.runOnIdle {
            desktopHolder.value = desktopHolder.value.copy(canvasOrientation = DesktopCanvasOrientation.PORTRAIT.id)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().assertTextContains("Rotate canvas", substring = true)
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("892×1984", substring = true)
        rule.onNodeWithTag("desktop_scale_125").performScrollTo().assertTextContains("892×1984", substring = true)

        // Fullscreen mode: Rotate screen + accurate landscape resolution
        rule.runOnIdle {
            desktopHolder.value = desktopHolder.value.copy(
                desktopFullscreen = true,
                surfaceViewWidth = 2480,
                surfaceViewHeight = 1116,
                canvasOrientation = DesktopCanvasOrientation.LANDSCAPE.id,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().assertIsDisplayed().assertTextContains("Rotate screen", substring = true)
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("1984×892", substring = true)
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(2, rotateClicks)
        assertEquals(2, collapseClicks)
    }

    @Test
    fun needsAxisFlipAndShouldDeferSurfaceAttachRespectFormAGuards() {
        assertTrue(needsAxisFlip(w = 1080, h = 2400, mode = DesktopOrientationMode.LANDSCAPE))
        assertFalse(needsAxisFlip(w = 2400, h = 1080, mode = DesktopOrientationMode.LANDSCAPE))
        assertTrue(needsAxisFlip(w = 2400, h = 1080, mode = DesktopOrientationMode.PORTRAIT))
        assertFalse(needsAxisFlip(w = 1080, h = 2400, mode = DesktopOrientationMode.PORTRAIT))
        assertFalse(needsAxisFlip(w = 1080, h = 2400, mode = DesktopOrientationMode.AUTO))
        assertFalse(needsAxisFlip(w = 2400, h = 1080, mode = DesktopOrientationMode.SENSOR))

        assertFalse(shouldDeferSurfaceAttach(1080, 2000, fullscreen = false, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
        assertFalse(shouldDeferSurfaceAttach(1080, 2400, fullscreen = true, DesktopCanvasOrientation.LANDSCAPE, DesktopOrientationMode.LANDSCAPE))
        assertFalse(shouldDeferSurfaceAttach(2400, 1080, fullscreen = true, DesktopCanvasOrientation.PORTRAIT, DesktopOrientationMode.PORTRAIT))
        assertTrue(shouldDeferSurfaceAttach(1080, 2400, fullscreen = true, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
        assertFalse(shouldDeferSurfaceAttach(2400, 1080, fullscreen = true, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
    }

    @Test
    fun settingsSubScreensFitInside360dpAt130PercentFont() {
        val screenIdx = mutableStateOf(0)
        val threeFingerEvents = mutableListOf<String>()
        val vpnModeEvents = mutableListOf<String>()

        setNarrowContent {
            when (screenIdx.value) {
                0 -> InputSettingsScreen(
                    state = AegisUiState(terminalFontSizeSp = 15),
                    onBack = {},
                    onSetDesktopThreeFingerTap = { threeFingerEvents.add(it) },
                )
                1 -> PowerSettingsScreen(
                    state = AegisUiState(screenOffFreezeDelaySec = 60, bootAutoStartEnabled = true, bootCircuitTripped = true),
                    onBack = {},
                )
                2 -> GraphicsDriversSettingsScreen(
                    state = AegisUiState(driverProfiles = listOf("turnip_kgsl_25_1")),
                    onBack = {},
                )
                else -> RegistrySettingsScreen(
                    mirrors = emptyList(),
                    creds = emptyList(),
                    onBack = {},
                    onSaveMirrors = {},
                    onSaveCred = { _, _, _ -> },
                    onDeleteCred = {},
                    vpnProxyMode = "auto",
                    transparentNetActive = true,
                    onSetVpnProxyMode = { vpnModeEvents.add(it) },
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        for (tag in listOf(
            "settings_extra_keys_row",
            "settings_terminal_font_slider",
            "settings_three_finger_middle_click",
            "settings_three_finger_open_hud",
            "settings_three_finger_disabled",
        )) {
            val b = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds 360dp root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
        rule.onNodeWithTag("settings_terminal_font_value").performScrollTo().assertTextContains("15sp")
        rule.onNodeWithTag("settings_three_finger_open_hud").performScrollTo().performClick()
        assertEquals(listOf("open_hud"), threeFingerEvents)

        rule.runOnIdle { screenIdx.value = 1 }
        rule.waitForIdle()
        for (tag in listOf("settings_freeze_60", "settings_boot_autostart_switch", "settings_reset_breaker_btn")) {
            val b = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds 360dp root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }

        rule.runOnIdle { screenIdx.value = 2 }
        rule.waitForIdle()
        for (tag in listOf("settings_import_driver_btn", "driver_remove_turnip_kgsl_25_1")) {
            val b = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds 360dp root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }

        rule.runOnIdle { screenIdx.value = 3 }
        rule.waitForIdle()
        for (tag in listOf("settings_legacy_proxy_not_needed", "settings_vpn_auto", "settings_vpn_on", "settings_vpn_off")) {
            val b = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds 360dp root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
        rule.onNodeWithTag("settings_vpn_off").performScrollTo().performClick()
        assertEquals(listOf("off"), vpnModeEvents)
    }
}
