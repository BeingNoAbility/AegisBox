package io.github.beingnoability.aegisbox.ui.workspace

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlin.math.abs
import org.connectbot.terminal.SelectionController
import org.connectbot.terminal.SelectionMode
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
class TerminalInteractionRegressionTest {

    @get:Rule
    val rule = createComposeRule()

    private class FakeSelectionController(
        initialActive: Boolean = false,
        private val copiedPayload: String = "selected-text",
    ) : SelectionController {
        var activeState by mutableStateOf(initialActive)
        var clearCalls = 0
        var copyCalls = 0
        var selectAllVisibleCalls = 0

        override val isSelectionActive: Boolean get() = activeState
        override fun startSelection(mode: SelectionMode) {
            activeState = true
        }
        override fun toggleSelection() {
            activeState = !activeState
        }
        override fun moveSelectionUp() = Unit
        override fun moveSelectionDown() = Unit
        override fun moveSelectionLeft() = Unit
        override fun moveSelectionRight() = Unit
        override fun toggleSelectionMode() = Unit
        override fun setSelectionMode(mode: SelectionMode) = Unit
        override fun selectAll() {
            activeState = true
        }
        override fun selectAllVisible() {
            selectAllVisibleCalls++
            activeState = true
        }
        override fun finishSelection() = Unit
        override fun copySelection(): String {
            copyCalls++
            activeState = false
            return copiedPayload
        }
        override fun clearSelection() {
            clearCalls++
            activeState = false
        }
    }

    private fun keyEvent(action: Int, keyCode: Int): ComposeKeyEvent =
        ComposeKeyEvent(AndroidKeyEvent(action, keyCode))

    // -------------------------------------------------------------------------
    // Item #1 — IME observed telemetry vs command state separation (zero timer)
    // -------------------------------------------------------------------------

    @Test
    fun imeVisibilityTelemetryNeverMutatesImeAllowedAndSingleTapReopensAfterBackDismissal() {
        var focusCount = 0
        var showCount = 0
        var hideCount = 0
        val controller = TerminalImeController(
            onRequestFocus = { focusCount++ },
            onShowKeyboard = { showCount++ },
            onHideKeyboard = { hideCount++ },
        )

        // Tap terminal while IME hidden -> allows IME, requests focus, shows IME
        controller.onTerminalTap()
        assertTrue(controller.imeAllowed)
        assertEquals(1, focusCount)
        assertEquals(1, showCount)
        assertEquals(0, hideCount)

        // Transient onImeVisibilityChanged(false) before animation completes MUST NOT break imeAllowed
        controller.onImeVisibilityChanged(false)
        assertTrue("onImeVisibilityChanged(false) must not clear imeAllowed", controller.imeAllowed)
        assertFalse(controller.imeVisible)

        // IME animates open -> observed visibility updates
        controller.onImeVisibilityChanged(true)
        assertTrue(controller.imeVisible)
        assertTrue(controller.imeAllowed)

        // Tapping terminal while already visible requests focus only (no redundant show)
        controller.onTerminalTap()
        assertEquals(2, focusCount)
        assertEquals(1, showCount)

        // User dismisses IME with system Back -> imeVisible=false, imeAllowed stays true
        controller.onImeVisibilityChanged(false)
        assertFalse(controller.imeVisible)
        assertTrue(controller.imeAllowed)

        // Single tap immediately calls show() without needing a 2nd tap
        controller.onTerminalTap()
        assertTrue(controller.imeAllowed)
        assertEquals(3, focusCount)
        assertEquals(2, showCount)
    }

    @Test
    fun imeToggleRebuildBoundarySyncAndFloatingKeyboardStayConsistent() {
        var focusCount = 0
        var showCount = 0
        var hideCount = 0
        val controller = TerminalImeController(
            onRequestFocus = { focusCount++ },
            onShowKeyboard = { showCount++ },
            onHideKeyboard = { hideCount++ },
        )

        // Toggle open when hidden
        controller.onToggleIme()
        assertTrue(controller.imeAllowed)
        assertEquals(1, focusCount)
        assertEquals(1, showCount)

        // Floating keyboard: Android keeps reporting imeVisible == false; imeAllowed must stay true
        repeat(5) { controller.onImeVisibilityChanged(false) }
        assertTrue("Floating keyboard must never have imeAllowed cleared by telemetry", controller.imeAllowed)

        // Explicit rebuild boundary (font size / session switch / reconnect / close) syncs imeAllowed = imeVisible
        controller.syncForRebuild()
        assertFalse("Dismissed/non-visible keyboard must not auto-pop on Terminal rebuild", controller.imeAllowed)

        // When keyboard IS visible, rebuild boundary preserves imeAllowed = true
        controller.onToggleIme()
        controller.onImeVisibilityChanged(true)
        controller.syncForRebuild()
        assertTrue(controller.imeAllowed)

        // Toggle while visible hides cleanly and disables imeAllowed
        controller.onToggleIme()
        assertFalse(controller.imeAllowed)
        assertEquals(1, hideCount)

        // Dispose clears observed telemetry only
        controller.onImeVisibilityChanged(true)
        controller.onDisposed()
        assertFalse(controller.imeVisible)
    }

    // -------------------------------------------------------------------------
    // Item #2 — Fixed-height 48dp toolbar + instant 1-tap paste at 360dp / 1.3x
    // -------------------------------------------------------------------------

    @Test
    fun narrowScreenToolbarFitsWithin360dpAndSwapsInPlaceToSelectionBarWithZeroHeightDelta() {
        val fakeSelection = FakeSelectionController(initialActive = false)
        var fontSizeSp by mutableIntStateOf(13)
        var normalPasteClicks = 0
        var selectionPasteClicks = 0
        var resetClicks = 0
        var reconnectClicks = 0
        var closeClicks = 0
        var customizeClicks = 0

        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(modifier = Modifier.fillMaxSize().testTag("narrow_term_viewport")) {
                        TerminalToolbar(
                            sessionTargets = listOf(1 to "ubuntu-workstation-01", 2 to "alpine-oci"),
                            activeId = 1,
                            fontSizeSp = fontSizeSp,
                            imeVisible = false,
                            selectionActive = fakeSelection.isSelectionActive,
                            onSelectSession = {},
                            onDecreaseFont = { fontSizeSp = (fontSizeSp - 1).coerceAtLeast(MIN_TERM_FONT_SP) },
                            onIncreaseFont = { fontSizeSp = (fontSizeSp + 1).coerceAtMost(MAX_TERM_FONT_SP) },
                            onPaste = { normalPasteClicks++ },
                            onToggleKeyboard = {},
                            onResetTty = { resetClicks++ },
                            onReconnect = { reconnectClicks++ },
                            onCloseSession = { closeClicks++ },
                            onSelectionPaste = {
                                fakeSelection.clearSelection()
                                selectionPasteClicks++
                            },
                            onSelectionCopy = { fakeSelection.copySelection() },
                            onSelectionSelectScreen = { fakeSelection.selectAllVisible() },
                            onSelectionClear = { fakeSelection.clearSelection() },
                            onOpenExtraKeyEditor = { customizeClicks++ },
                        )
                    }
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_term_viewport").getUnclippedBoundsInRoot()
        val normalHostBounds = rule.onNodeWithTag("terminal_toolbar_host").assertIsDisplayed().getUnclippedBoundsInRoot()
        val normalHeight = normalHostBounds.bottom - normalHostBounds.top
        assertTrue("Expected 48dp normal toolbar height, got $normalHeight", abs(normalHeight.value - 48f) <= 1f)

        // Slim 3-button inline bar keeps paste/keyboard/more inside 360dp and leaves wide room for session chips
        val pasteBounds = rule.onNodeWithTag("terminal_paste_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val kbBounds = rule.onNodeWithTag("terminal_keyboard_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val moreBounds = rule.onNodeWithTag("terminal_more_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val chipsBounds = rule.onNodeWithTag("terminal_session_chips").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("terminal_paste_btn right ${pasteBounds.right} exceeds ${rootBounds.right}", pasteBounds.right <= rootBounds.right + 1.dp)
        assertTrue("terminal_keyboard_btn right ${kbBounds.right} exceeds ${rootBounds.right}", kbBounds.right <= rootBounds.right + 1.dp)
        assertTrue("terminal_more_btn right ${moreBounds.right} exceeds ${rootBounds.right}", moreBounds.right <= rootBounds.right + 1.dp)
        assertTrue("Slim toolbar must give session chips >= 200dp width, got ${chipsBounds.right - chipsBounds.left}", (chipsBounds.right - chipsBounds.left) >= 200.dp)

        // Destructive close & secondary actions must NOT appear inline before opening overflow menu
        rule.onNodeWithTag("terminal_close_session_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_reset_tty_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_font_inc_btn").assertDoesNotExist()

        rule.onNodeWithTag("terminal_paste_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, normalPasteClicks)

        // Overflow menu: font A+/A- adjust smoothly without dismissing the menu
        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_more_menu").assertIsDisplayed()
        rule.onNodeWithTag("terminal_font_value").assertTextEquals("13sp")
        rule.onNodeWithTag("terminal_font_inc_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_more_menu").assertIsDisplayed()
        rule.onNodeWithTag("terminal_font_value").assertTextEquals("14sp")
        rule.onNodeWithTag("terminal_font_dec_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_more_menu").assertIsDisplayed()
        rule.onNodeWithTag("terminal_font_value").assertTextEquals("13sp")

        // Reset TTY, Customize Extra Keys, Reconnect, and Close Session inside overflow menu
        rule.onNodeWithTag("terminal_reset_tty_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, resetClicks)

        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.onNodeWithTag("terminal_menu_customize_keys").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, customizeClicks)

        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.onNodeWithTag("terminal_reconnect_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, reconnectClicks)

        rule.onNodeWithTag("terminal_more_btn").performClick()
        rule.onNodeWithTag("terminal_close_session_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, closeClicks)

        // Activate selection -> swaps in-place to selection bar with IDENTICAL 48dp height
        rule.runOnIdle { fakeSelection.activeState = true }
        rule.waitForIdle()

        val selHostBounds = rule.onNodeWithTag("terminal_toolbar_host").assertIsDisplayed().getUnclippedBoundsInRoot()
        val selHeight = selHostBounds.bottom - selHostBounds.top
        assertTrue("Selection bar height delta must be 0dp (normal=$normalHeight, sel=$selHeight)", abs(selHeight.value - normalHeight.value) <= 0.5f)
        rule.onNodeWithTag("terminal_selection_bar").assertIsDisplayed()

        // Verify all 4 buttons are displayed in exact left-to-right order: Paste -> Copy -> Screen -> Clear
        val selPaste = rule.onNodeWithTag("terminal_selection_paste_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val selCopy = rule.onNodeWithTag("terminal_selection_copy_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val selAll = rule.onNodeWithTag("terminal_selection_all_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        val selClear = rule.onNodeWithTag("terminal_selection_clear_btn").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Paste must precede Copy", selPaste.left < selCopy.left)
        assertTrue("Copy must precede Screen", selCopy.left < selAll.left)
        assertTrue("Screen must precede Clear", selAll.left < selClear.left)

        // Screen button selects visible screen
        rule.onNodeWithTag("terminal_selection_all_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, fakeSelection.selectAllVisibleCalls)
        assertTrue(fakeSelection.isSelectionActive)

        // Paste button clears selection, triggers paste, and restores normal bar
        rule.onNodeWithTag("terminal_selection_paste_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, selectionPasteClicks)
        assertEquals(1, fakeSelection.clearCalls)
        assertFalse(fakeSelection.isSelectionActive)
        rule.onNodeWithTag("terminal_paste_btn").assertIsDisplayed()

        // Copy & Clear actions
        rule.runOnIdle { fakeSelection.activeState = true }
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_selection_copy_btn").performClick()
        rule.waitForIdle()
        assertEquals(1, fakeSelection.copyCalls)
        assertFalse(fakeSelection.isSelectionActive)

        rule.runOnIdle { fakeSelection.activeState = true }
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_selection_clear_btn").performClick()
        rule.waitForIdle()
        assertEquals(2, fakeSelection.clearCalls)
        assertFalse(fakeSelection.isSelectionActive)
    }

    @Test
    fun moreMenuStaysAvailableWithoutActiveSessionAndHidesSessionOnlyActions() {
        var customizeClicks = 0
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                TerminalSessionToolbar(
                    sessionTargets = emptyList(),
                    activeId = null,
                    fontSizeSp = 15,
                    showSoftKeyboard = false,
                    onSelectSession = {},
                    onDecreaseFont = {},
                    onIncreaseFont = {},
                    onToggleKeyboard = {},
                    onResetTty = {},
                    onReconnect = {},
                    onCloseSession = {},
                    onOpenExtraKeyEditor = { customizeClicks++ },
                )
            }
        }

        rule.onNodeWithTag("terminal_more_btn").assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("terminal_more_menu").assertIsDisplayed()
        rule.onNodeWithTag("terminal_font_value").assertTextEquals("15sp")
        rule.onNodeWithTag("terminal_reset_tty_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_reconnect_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_close_session_btn").assertDoesNotExist()
        rule.onNodeWithTag("terminal_menu_customize_keys").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, customizeClicks)
    }

    // -------------------------------------------------------------------------
    // Item #4 — Post-selection Enter key intercept
    // -------------------------------------------------------------------------

    @Test
    fun interceptTerminalKeyClearsSelectionOnlyOnEnterAndNumPadEnterKeyDown() {
        val sc = FakeSelectionController(initialActive = true)

        // KeyDown(Key.Enter) clears selection and returns false so Enter proceeds to KeyboardHandler
        val enterConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_ENTER))
        assertFalse(enterConsumed)
        assertFalse(sc.isSelectionActive)
        assertEquals(1, sc.clearCalls)

        // KeyDown(Key.NumPadEnter) also clears selection and returns false
        sc.activeState = true
        val numPadConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_NUMPAD_ENTER))
        assertFalse(numPadConsumed)
        assertFalse(sc.isSelectionActive)
        assertEquals(2, sc.clearCalls)

        // KeyDown(Key.DirectionDown) preserves selection for hardware arrow nudging and returns false
        sc.activeState = true
        val downConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_DPAD_DOWN))
        assertFalse(downConsumed)
        assertTrue(sc.isSelectionActive)
        assertEquals(2, sc.clearCalls)

        // KeyDown(Key.Escape) preserves selection so termlib's Esc handler cancels it cleanly
        val escConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_ESCAPE))
        assertFalse(escConsumed)
        assertTrue(sc.isSelectionActive)
        assertEquals(2, sc.clearCalls)

        // KeyUp(Key.Enter) is a no-op and returns false
        val keyUpConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_ENTER))
        assertFalse(keyUpConsumed)
        assertTrue(sc.isSelectionActive)
        assertEquals(2, sc.clearCalls)

        // Inactive selection is a no-op returning false
        sc.activeState = false
        val inactiveConsumed = interceptTerminalKey(sc, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_ENTER))
        assertFalse(inactiveConsumed)
        assertEquals(2, sc.clearCalls)

        // Null SelectionController is a safe no-op returning false
        assertFalse(interceptTerminalKey(null, keyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_ENTER)))
    }
}
