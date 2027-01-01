package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.settings.ExtraKeyEditorScreen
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
@Config(sdk = [35])
class WorkstationWave2UiTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun terminalToolbarResetTtyAndSharedExtraKeysBarFireCleanly() {
        var fontSizeSp by mutableIntStateOf(13)
        var resetClicks = 0
        var toolbarCustomizeClicks = 0
        var extraBarCustomizeClicks = 0
        val firedKeys = mutableListOf<ExtraKeyId>()
        var mods by mutableStateOf(ExtraKeyModifiers())

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                Column {
                    TerminalSessionToolbar(
                        sessionTargets = listOf(1 to "ubuntu-dev"),
                        activeId = 1,
                        fontSizeSp = fontSizeSp,
                        showSoftKeyboard = false,
                        onSelectSession = {},
                        onDecreaseFont = { fontSizeSp = (fontSizeSp - 1).coerceAtLeast(MIN_TERM_FONT_SP) },
                        onIncreaseFont = { fontSizeSp = (fontSizeSp + 1).coerceAtMost(MAX_TERM_FONT_SP) },
                        onToggleKeyboard = {},
                        onResetTty = { resetClicks++ },
                        onReconnect = {},
                        onCloseSession = {},
                        onOpenExtraKeyEditor = { toolbarCustomizeClicks++ },
                    )
                    AegisExtraKeysBar(
                        layout = ExtraKeyDefaults.PRESET_COMPACT_1ROW,
                        modifiers = mods,
                        onModifiersChange = { mods = it },
                        onKeyTriggered = { firedKeys.add(it) },
                        respectCutout = false,
                        onOpenCustomize = { extraBarCustomizeClicks++ },
                    )
                }
            }
        }

        // Slim 3-button bar hides Reset TTY and Close Session inside overflow menu
        rule.onNodeWithTag("terminal_reset_tty_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_close_session_btn").assertDoesNotExist()

        rule.onNodeWithTag("terminal_more_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_font_inc_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_font_value").assertTextEquals("14sp")
        rule.onNodeWithTag("terminal_reset_tty_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.onNodeWithTag("terminal_menu_customize_keys").assertIsDisplayed().performClick()
        rule.onNodeWithTag("extra_key_ESC").assertIsDisplayed().performClick()
        rule.onNodeWithTag("extra_keys_customize_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()

        assertEquals(14, fontSizeSp)
        assertEquals(1, resetClicks)
        assertEquals(1, toolbarCustomizeClicks)
        assertEquals(listOf(ExtraKeyId.ESC), firedKeys)
        assertEquals(1, extraBarCustomizeClicks)
    }

    @Test
    fun desktopFloatingControlsExposesOrthogonalAspectScaleExtraKeysAndGestureGuide() {
        var selectedAspect = DesktopAspectMode.AUTO_FIT.id
        var selectedScale = DesktopDisplayScale.COMFORT_125.id
        var extraKeysToggled = 0
        var guideOpened = 0
        var displaySettingsOpened = 0
        var showGuide by mutableStateOf(false)
        var zoomResetClicked = false

        rule.setContent {
            val density = LocalDensity.current
            val wPx = with(density) { 420.dp.toPx() }
            val hPx = with(density) { 740.dp.toPx() }
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                Box(Modifier.size(420.dp, 740.dp)) {
                    DesktopZoomResetPill(zoom = 2.0f, onReset = { zoomResetClicked = true })
                    DesktopFloatingControlBall(
                        desktop = DesktopUiState(
                            desktopConnected = true,
                            surfaceViewWidth = 2480,
                            surfaceViewHeight = 1116,
                            aspectMode = selectedAspect,
                            displayScale = selectedScale,
                        ),
                        containerWidthPx = wPx,
                        containerHeightPx = hPx,
                        showImeBar = false,
                        showExtraKeysBar = false,
                        onToggleFullscreen = {},
                        onToggleTouchpad = {},
                        onSelectPreset = { selectedAspect = it },
                        onSelectAspectMode = { selectedAspect = it },
                        onSelectDisplayScale = { selectedScale = it },
                        onToggleFps = {},
                        onToggleIme = {},
                        onToggleExtraKeys = { extraKeysToggled++ },
                        onOpenGestureGuide = {
                            guideOpened++
                            showGuide = true
                        },
                        onOpenDisplaySettings = { displaySettingsOpened++ },
                        onPasteClipboard = {},
                        onToggleExternalMonitor = {},
                        onReconnect = {},
                    )
                    if (showGuide) {
                        DesktopGestureGuideDialog(onDismiss = { showGuide = false })
                    }
                }
            }
        }

        rule.onNodeWithTag("desktop_zoom_reset_pill").assertIsDisplayed().assertTextContains("2.0x", substring = true).performClick()
        assertTrue(zoomResetClicked)

        rule.onNodeWithTag("desktop_floating_ball").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_display_accordion").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("desktop_hud_computed_res", useUnmergedTree = true).assertTextContains("1984×892", substring = true)
        rule.onNodeWithTag("desktop_hud_display_accordion").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_scale_100").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("desktop_aspect_1080p").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("desktop_hud_extra_keys").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("100", selectedScale)
        assertEquals("1080p", selectedAspect)
        assertEquals(1, extraKeysToggled)

        rule.onNodeWithTag("desktop_floating_ball").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_settings_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, displaySettingsOpened)

        rule.onNodeWithTag("desktop_floating_ball").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_gesture_guide_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_gesture_guide_dialog").assertIsDisplayed()
        assertEquals(1, guideOpened)
        rule.onNodeWithTag("desktop_gesture_guide_close").performClick()
    }

    @Test
    fun extraKeyEditorSupportsPresetsRowEditingPickerAndStrictJsonValidation() {
        var terminalLayout by mutableStateOf(ExtraKeyDefaults.PRESET_COMPACT_1ROW)
        var desktopLayout by mutableStateOf(ExtraKeyDefaults.PRESET_DESKTOP_2ROW)
        var shareLayout by mutableStateOf(false)
        var resetCalls = 0

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ExtraKeyEditorScreen(
                    initialTarget = "terminal",
                    terminalLayout = terminalLayout,
                    desktopLayout = desktopLayout,
                    shareLayout = shareLayout,
                    onBack = {},
                    onSaveLayout = { target, layout ->
                        if (shareLayout || target != "desktop") terminalLayout = layout else desktopLayout = layout
                    },
                    onSaveRawJson = { target, raw ->
                        parseExtraKeyLayoutJson(raw).onSuccess { cfg ->
                            if (shareLayout || target != "desktop") terminalLayout = cfg else desktopLayout = cfg
                        }
                    },
                    onSetShareLayout = { shareLayout = it },
                    onResetDefault = {
                        resetCalls++
                        terminalLayout = ExtraKeyDefaults.PRESET_COMPACT_1ROW
                    },
                )
            }
        }

        // Apply Dev 2-Row preset
        rule.onNodeWithTag("extra_keys_preset_dev_2row").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(2, terminalLayout.rows.size)

        // Increment to 3 rows
        rule.onNodeWithTag("extra_keys_row_inc").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(3, terminalLayout.rows.size)

        // Tap cell (0,0) and change primary key to F12
        rule.onNodeWithTag("editor_row_0").performScrollTo()
        rule.onNodeWithTag("editor_cell_0_0").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("extra_key_picker_dialog").assertIsDisplayed()
        rule.onNodeWithTag("extra_key_pick_F12").performScrollTo().performClick()
        rule.onNodeWithTag("extra_key_picker_confirm").performClick()
        rule.waitForIdle()
        assertEquals(ExtraKeyId.F12, terminalLayout.rows[0][0].primary)

        // Toggle Share switch
        rule.onNodeWithTag("extra_keys_share_switch").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(shareLayout)

        // Reset Default
        rule.onNodeWithTag("extra_keys_reset_btn").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, resetCalls)

        // Expand Advanced JSON and test invalid schema rejection + valid JSON apply
        rule.onNodeWithTag("extra_keys_json_toggle").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("extra_keys_json_input").performScrollTo().performTextReplacement("""{"rows":[]}""")
        rule.onNodeWithTag("extra_keys_json_apply").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("extra_keys_json_error").assertIsDisplayed()

        rule.onNodeWithTag("extra_keys_json_input").performScrollTo()
            .performTextReplacement("""{"rows":[[{"primary":"ESC","swipeUp":"TILDE"},{"primary":"CTRL"}]]}""")
        rule.onNodeWithTag("extra_keys_json_apply").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, terminalLayout.rows.size)
        assertEquals(2, terminalLayout.rows[0].size)
        assertEquals(ExtraKeyId.TILDE, terminalLayout.rows[0][0].swipeUp)
    }
}
