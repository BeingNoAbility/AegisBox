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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.ui.settings.DesktopDisplaySettingsCard
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopControlPanel
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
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

        // Default selections are LANDSCAPE for both canvas and fullscreen orientation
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
    fun settingsTabIntegratesDesktopDisplayCardWithSingleCutoutSwitch() {
        val canvasEvents = mutableListOf<String>()
        val fullscreenOrientationEvents = mutableListOf<String>()
        val autoFullscreenEvents = mutableListOf<Boolean>()
        val cutoutEvents = mutableListOf<Boolean>()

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
                onSetDesktopCutoutSafeArea = { cutoutEvents.add(it) },
                onSetDesktopAutoFullscreen = { autoFullscreenEvents.add(it) },
                onSetDesktopCanvasOrientation = { canvasEvents.add(it) },
                onSetDesktopFullscreenOrientation = { fullscreenOrientationEvents.add(it) },
            )
        }

        rule.onNodeWithTag("settings_desktop_display_card").performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithTag("settings_cutout_safe_switch").assertCountEquals(1)

        rule.onNodeWithTag("settings_canvas_portrait").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("settings_orientation_sensor").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("settings_auto_fullscreen_switch").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("settings_cutout_safe_switch").performScrollTo().assertIsDisplayed().performClick()

        assertEquals(listOf("portrait"), canvasEvents)
        assertEquals(listOf("sensor"), fullscreenOrientationEvents)
        assertEquals(listOf(true), autoFullscreenEvents)
        assertEquals(listOf(true), cutoutEvents)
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

        // Windowed mode: Rotate canvas + landscape computed resolution (1984×892)
        rule.onNodeWithTag("desktop_hud_rotate").performScrollTo().assertIsDisplayed().assertTextContains("Rotate canvas", substring = true)
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("1984×892")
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
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("892×1984")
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
        rule.onNodeWithTag("desktop_hud_computed_res").performScrollTo().assertTextContains("1984×892")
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

        // Windowed mode NEVER defers attach (zero 250ms stall on tab switch)
        assertFalse(shouldDeferSurfaceAttach(1080, 2000, fullscreen = false, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
        // Fixed canvas NEVER defers attach even in fullscreen
        assertFalse(shouldDeferSurfaceAttach(1080, 2400, fullscreen = true, DesktopCanvasOrientation.LANDSCAPE, DesktopOrientationMode.LANDSCAPE))
        assertFalse(shouldDeferSurfaceAttach(2400, 1080, fullscreen = true, DesktopCanvasOrientation.PORTRAIT, DesktopOrientationMode.PORTRAIT))
        // Only fullscreen + MATCH_WINDOW + axis mismatch defers
        assertTrue(shouldDeferSurfaceAttach(1080, 2400, fullscreen = true, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
        assertFalse(shouldDeferSurfaceAttach(2400, 1080, fullscreen = true, DesktopCanvasOrientation.MATCH_WINDOW, DesktopOrientationMode.LANDSCAPE))
    }
}
