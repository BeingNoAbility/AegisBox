package io.github.beingnoability.aegisbox.ui.workspace

import android.view.PointerIcon
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.ExternalMonitorInfo
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.ExternalInputDeviceInfo
import io.github.beingnoability.aegisbox.ui.ExternalInputUiState
import io.github.beingnoability.aegisbox.ui.settings.InputSettingsScreen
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
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class ExternalInputUiTest {

    @get:Rule
    val rule = createComposeRule()

    private val usbKeyboard = ExternalInputDeviceInfo(
        path = "/dev/input/event12",
        name = "USB Mechanical Keyboard",
        bus = "usb",
        vendorId = 0x046D,
        productId = 0xC33F,
        isKeyboard = true,
        isMouse = false,
        grabbed = false,
    )

    private val btMouse = ExternalInputDeviceInfo(
        path = "/dev/input/event13",
        name = "Bluetooth Wireless Mouse",
        bus = "bluetooth",
        vendorId = 0x046D,
        productId = 0xB023,
        isKeyboard = false,
        isMouse = true,
        grabbed = false,
    )

    private val forbiddenJargon = listOf("eviocgrab", "evdev", "xi2", "ioctl", "uinput", "so_peercred")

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

    private fun assertWithinViewportWidth(tag: String, rootBounds: DpRect, scroll: Boolean = false) {
        val finder = if (scroll) rule.onNodeWithTag(tag).performScrollTo() else rule.onNodeWithTag(tag)
        val bounds = finder.assertIsDisplayed().getUnclippedBoundsInRoot()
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

    private fun assertNoTechnicalJargon() {
        val root = rule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        fun walk(node: SemanticsNode) {
            val texts = buildList {
                node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { add(it) }
            }
            for (raw in texts) {
                val lower = raw.lowercase(Locale.ROOT)
                for (term in forbiddenJargon) {
                    assertFalse("UI must not expose technical jargon '$term' in \"$raw\"", lower.contains(term))
                }
            }
            node.children.forEach(::walk)
        }
        walk(root)
    }

    @Test
    fun badgeRendersNothingWhenNoExternalDevicesConnected() {
        setNarrowContent {
            DesktopExternalInputBadge(
                state = ExternalInputUiState(devices = emptyList()),
                onToggleCapture = {},
            )
        }
        rule.onNodeWithTag("desktop_ext_input_badge").assertDoesNotExist()
        rule.onNodeWithTag("desktop_ext_input_badge_label", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun badgeRendersAllThreeScopesUncapturedAndCapturedCleanlyAt360dp130Percent() {
        val stateHolder = mutableStateOf(ExternalInputUiState(devices = listOf(usbKeyboard, btMouse)))
        var toggleCount = 0

        setNarrowContent {
            Box(modifier = Modifier.padding(10.dp)) {
                DesktopExternalInputBadge(
                    state = stateHolder.value,
                    onToggleCapture = { toggleCount++ },
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()

        val cases = listOf(
            ExternalInputUiState(devices = listOf(usbKeyboard, btMouse)) to "Capture K+M",
            ExternalInputUiState(
                devices = listOf(usbKeyboard, btMouse),
                captureActive = true,
                grabbedKeyboard = true,
                grabbedMouse = true,
                grabbedCount = 2,
            ) to "Captured (K+M) · RCtrl+RAlt",
            ExternalInputUiState(devices = listOf(usbKeyboard)) to "Capture Keyboard",
            ExternalInputUiState(
                devices = listOf(usbKeyboard),
                captureActive = true,
                grabbedKeyboard = true,
                grabbedCount = 1,
            ) to "Captured (Keyboard) · RCtrl+RAlt",
            ExternalInputUiState(devices = listOf(btMouse)) to "Capture Mouse",
            ExternalInputUiState(
                devices = listOf(btMouse),
                captureActive = true,
                grabbedMouse = true,
                grabbedCount = 1,
            ) to "Captured (Mouse) · RCtrl+RAlt",
        )

        cases.forEachIndexed { idx, (uiState, expectedLabel) ->
            rule.runOnIdle { stateHolder.value = uiState }
            rule.waitForIdle()
            assertWithinViewportWidth("desktop_ext_input_badge", rootBounds)
            rule.onNodeWithTag("desktop_ext_input_badge_label", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextEquals(expectedLabel)
            assertSingleLineNotEllipsized("desktop_ext_input_badge_label")
            assertNoTechnicalJargon()
            rule.onNodeWithTag("desktop_ext_input_badge").performClick()
            rule.waitForIdle()
            assertEquals(idx + 1, toggleCount)
        }
    }

    @Test
    fun badgeRendersPausedStateForAllThreeScopesWithoutEllipsizingAt360dp130Percent() {
        val stateHolder = mutableStateOf(
            ExternalInputUiState(
                devices = listOf(usbKeyboard, btMouse),
                userGrabRequested = true,
                captureActive = false,
            ),
        )
        var toggleCount = 0

        setNarrowContent {
            Box(modifier = Modifier.padding(10.dp)) {
                DesktopExternalInputBadge(
                    state = stateHolder.value,
                    onToggleCapture = { toggleCount++ },
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val pausedCases = listOf(
            ExternalInputUiState(
                devices = listOf(usbKeyboard, btMouse),
                userGrabRequested = true,
                captureActive = false,
            ) to "Paused (K+M)",
            ExternalInputUiState(
                devices = listOf(usbKeyboard),
                userGrabRequested = true,
                captureActive = false,
            ) to "Paused (Keyboard)",
            ExternalInputUiState(
                devices = listOf(btMouse),
                userGrabRequested = true,
                captureActive = false,
            ) to "Paused (Mouse)",
        )

        pausedCases.forEachIndexed { idx, (uiState, expectedLabel) ->
            rule.runOnIdle { stateHolder.value = uiState }
            rule.waitForIdle()
            assertWithinViewportWidth("desktop_ext_input_badge", rootBounds)
            rule.onNodeWithTag("desktop_ext_input_badge_label", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextEquals(expectedLabel)
            assertSingleLineNotEllipsized("desktop_ext_input_badge_label")
            assertNoTechnicalJargon()
            rule.onNodeWithTag("desktop_ext_input_badge").performClick()
            rule.waitForIdle()
            assertEquals(idx + 1, toggleCount)
        }
    }

    @Test
    fun inputSettingsAutoCaptureSwitchDefaultsOffTogglesCleanlyWithZeroJargonAt360dp130Percent() {
        val stateHolder = mutableStateOf(AegisUiState())
        val events = mutableListOf<Boolean>()
        assertFalse("desktopAutoCaptureExternalInput must default OFF", stateHolder.value.desktopAutoCaptureExternalInput)

        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            InputSettingsScreen(
                state = stateHolder.value,
                onBack = {},
                onSetDesktopAutoCaptureExternalInput = { enabled ->
                    events.add(enabled)
                    stateHolder.value = stateHolder.value.copy(desktopAutoCaptureExternalInput = enabled)
                },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("settings_auto_capture_ext_input_switch", rootBounds, scroll = true)
        rule.onNodeWithText("Auto-capture external keyboard & mouse").assertIsDisplayed()
        rule.onNodeWithText("Send shortcuts like Win, Alt+Tab, and Ctrl+Space directly to Linux when connected").assertIsDisplayed()
        assertNoTechnicalJargon()

        rule.onNodeWithTag("settings_auto_capture_ext_input_switch").assertIsOff().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_auto_capture_ext_input_switch").assertIsOn().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("settings_auto_capture_ext_input_switch").assertIsOff()
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun externalMonitorTrackpadSurfaceGatesButtonAndAppliesNullPointerIconWhenMouseGrabbed() {
        val extState = mutableStateOf(ExternalInputUiState())
        var toggleClicks = 0
        var trackpadClicks = 0
        var capturedHostView: View? = null

        setNarrowContent {
            capturedHostView = LocalView.current
            ExternalMonitorTrackpadSurface(
                pointerX = 640,
                pointerY = 360,
                onRelativeMove = { _, _ -> },
                onClick = { trackpadClicks++ },
                externalInput = extState.value,
                onToggleExternalInputCapture = { toggleClicks++ },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val hostView = requireNotNull(capturedHostView)
        val initialIcon = hostView.pointerIcon

        // Invisible when no external device is connected
        rule.onNodeWithTag("external_monitor_ext_input_btn").assertDoesNotExist()

        // Connect external K+M -> Capture button appears cleanly inside 360dp / 1.3x
        rule.runOnIdle { extState.value = ExternalInputUiState(devices = listOf(usbKeyboard, btMouse)) }
        rule.waitForIdle()
        assertWithinViewportWidth("external_monitor_ext_input_btn", rootBounds)
        rule.onNodeWithTag("external_monitor_ext_input_btn").assertTextContains("Capture K+M").performClick()
        rule.waitForIdle()
        assertEquals(1, toggleClicks)
        assertEquals("Tapping capture button must not leak a trackpad click", 0, trackpadClicks)

        // Captured with grabbed mouse -> shows Release label & hides host pointer icon
        rule.runOnIdle {
            extState.value = ExternalInputUiState(
                devices = listOf(usbKeyboard, btMouse),
                captureActive = true,
                grabbedKeyboard = true,
                grabbedMouse = true,
                grabbedCount = 2,
            )
        }
        rule.waitForIdle()
        assertWithinViewportWidth("external_monitor_ext_input_btn", rootBounds)
        rule.onNodeWithTag("external_monitor_ext_input_btn").assertTextContains("Release external input")
        assertNoTechnicalJargon()

        val expectedNullIcon = PointerIcon.getSystemIcon(hostView.context, PointerIcon.TYPE_NULL)
        assertEquals("External monitor view must hide cursor while mouse is grabbed", expectedNullIcon, hostView.pointerIcon)

        rule.onNodeWithTag("external_monitor_ext_input_btn").performClick()
        rule.waitForIdle()
        assertEquals(2, toggleClicks)
        assertEquals(0, trackpadClicks)

        // Paused-while-HUD-open (userGrabRequested=true, captureActive=false) -> shows Paused (K+M)
        rule.runOnIdle {
            extState.value = ExternalInputUiState(
                devices = listOf(usbKeyboard, btMouse),
                userGrabRequested = true,
                captureActive = false,
            )
        }
        rule.waitForIdle()
        assertWithinViewportWidth("external_monitor_ext_input_btn", rootBounds)
        rule.onNodeWithTag("external_monitor_ext_input_btn").assertTextContains("Paused (K+M)")
        assertNoTechnicalJargon()

        // Release mouse -> restores previous pointer icon
        rule.runOnIdle { extState.value = ExternalInputUiState(devices = listOf(usbKeyboard, btMouse)) }
        rule.waitForIdle()
        assertEquals("Releasing mouse must restore previous host pointer icon", initialIcon, hostView.pointerIcon)
    }

    @Test
    fun hudOverflowMenuAndHintPillRespectZeroBloatAndFit360dp130Percent() {
        val bridgeState = mutableStateOf(ExternalInputHudBridge())
        var toggleClicks = 0
        var collapseClicks = 0
        val showHint = mutableStateOf(true)

        setNarrowContent {
            CompositionLocalProvider(LocalExternalInputHudBridge provides bridgeState.value) {
                Box(Modifier.fillMaxSize()) {
                    DesktopControlPanel(
                        desktop = DesktopUiState(desktopConnected = true),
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
                    )
                    if (showHint.value) {
                        DesktopExternalInputHintPill(
                            text = stringResource(R.string.desktop_ext_input_capture_hint),
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("desktop_ext_input_hint_pill", rootBounds)
        assertNoTechnicalJargon()

        // Without external hardware: overflow menu omits external input item completely
        rule.runOnIdle { showHint.value = false }
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_fps").assertIsDisplayed()
        rule.onNodeWithTag("desktop_hud_overflow_ext_input").assertDoesNotExist()
        rule.onNodeWithTag("desktop_hud_overflow_fps").performClick()
        rule.waitForIdle()

        // Mouse-only uncaptured -> displays device-specific "Capture mouse" label
        rule.runOnIdle {
            bridgeState.value = ExternalInputHudBridge(
                externalInput = ExternalInputUiState(devices = listOf(btMouse)),
                onToggleCapture = { toggleClicks++ },
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_ext_input")
            .assertIsDisplayed()
            .assertTextContains("Capture Mouse")
            .performClick()
        rule.waitForIdle()
        assertEquals(1, toggleClicks)
        assertEquals(1, collapseClicks)

        // K+M uncaptured -> displays "Capture K+M"
        rule.runOnIdle {
            bridgeState.value = ExternalInputHudBridge(
                externalInput = ExternalInputUiState(devices = listOf(usbKeyboard, btMouse)),
                onToggleCapture = { toggleClicks++ },
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_ext_input")
            .assertIsDisplayed()
            .assertTextContains("Capture K+M")
            .performClick()
        rule.waitForIdle()
        assertEquals(2, toggleClicks)
        assertEquals(2, collapseClicks)

        // Paused-while-HUD-open (userGrabRequested=true, captureActive=false): MUST STILL show "Release external input"!
        rule.runOnIdle {
            bridgeState.value = ExternalInputHudBridge(
                externalInput = ExternalInputUiState(
                    devices = listOf(usbKeyboard, btMouse),
                    userGrabRequested = true,
                    captureActive = false,
                ),
                onToggleCapture = { toggleClicks++ },
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_hud_overflow_ext_input")
            .assertIsDisplayed()
            .assertTextContains("Release external input")
            .performClick()
        rule.waitForIdle()
        assertEquals(3, toggleClicks)
        assertEquals(3, collapseClicks)
    }

    @Test
    fun combinedDpMonitorAndExternalInputBadgesWrapWithoutEllipsizingHotkeyAt360dp130Percent() {
        val extState = ExternalInputUiState(
            devices = listOf(usbKeyboard),
            userGrabRequested = true,
            captureActive = true,
            grabbedKeyboard = true,
        )
        val monitor = ExternalMonitorInfo(displayId = 2, name = "USB-C DP", width = 1920, height = 1080, refreshHz = 60f)
        val containerWidth = mutableStateOf(360.dp)

        setNarrowContent {
            Box(Modifier.width(containerWidth.value).padding(horizontal = 10.dp, vertical = 10.dp)) {
                DesktopTopStartBadges(
                    externalMonitor = monitor,
                    externalMonitorActive = true,
                    onToggleExternalMonitor = {},
                    externalInput = extState,
                    showExternalInputBadge = true,
                    onToggleExternalInputCapture = {},
                )
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertWithinViewportWidth("desktop_dp_badge", rootBounds)
        assertWithinViewportWidth("desktop_ext_input_badge", rootBounds)
        val dpBounds = rule.onNodeWithTag("desktop_dp_badge").getUnclippedBoundsInRoot()
        val extBounds = rule.onNodeWithTag("desktop_ext_input_badge").getUnclippedBoundsInRoot()
        assertTrue(
            "DP + external input badges must not overlap (dp=$dpBounds, ext=$extBounds)",
            extBounds.top >= dpBounds.bottom - 1.dp || extBounds.left >= dpBounds.right - 1.dp,
        )
        assertSingleLineNotEllipsized("desktop_ext_input_badge_label")
        assertNoTechnicalJargon()

        // Force narrow width where both buttons exceed 1 line -> FlowRow MUST wrap onto Row 2 without overlap
        rule.runOnIdle { containerWidth.value = 110.dp }
        rule.waitForIdle()
        val wrappedDp = rule.onNodeWithTag("desktop_dp_badge").getUnclippedBoundsInRoot()
        val wrappedExt = rule.onNodeWithTag("desktop_ext_input_badge").getUnclippedBoundsInRoot()
        assertTrue(
            "FlowRow must wrap external input badge below DP badge when combined width exceeds container (dp=$wrappedDp, ext=$wrappedExt)",
            wrappedExt.top >= wrappedDp.bottom - 1.dp,
        )
        assertSingleLineNotEllipsized("desktop_ext_input_badge_label")
    }
}
