package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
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
class AegisExtraKeysBarUiTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun rendersMultiRowBarSupportsModifierLatchLockFnLayerSwipeUpAndSideButtons() {
        var modifiers by mutableStateOf(ExtraKeyModifiers())
        val fired = mutableListOf<ExtraKeyId>()
        var customized = false
        var collapsed = false

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                AegisExtraKeysBar(
                    layout = ExtraKeyDefaults.PRESET_DESKTOP_2ROW,
                    modifiers = modifiers,
                    onModifiersChange = { modifiers = it },
                    onKeyTriggered = { fired.add(it) },
                    respectCutout = false,
                    onOpenCustomize = { customized = true },
                    onCollapse = { collapsed = true },
                )
            }
        }

        rule.onNodeWithTag("aegis_extra_keys_bar").assertIsDisplayed()
        rule.onNodeWithTag("extra_keys_row_0").assertIsDisplayed()
        rule.onNodeWithTag("extra_keys_row_1").assertIsDisplayed()

        // Single tap CTRL -> LATCHED
        rule.onNodeWithTag("extra_key_CTRL").performClick()
        rule.waitForIdle()
        assertEquals(ModifierLatchState.LATCHED, modifiers.ctrl)

        // Rapid second tap CTRL (<300ms) -> LOCKED + renders 4dp lock dot
        rule.onNodeWithTag("extra_key_CTRL").performClick()
        rule.waitForIdle()
        assertEquals(ModifierLatchState.LOCKED, modifiers.ctrl)
        rule.onNodeWithTag("extra_key_lock_dot_CTRL").assertIsDisplayed()

        // Third tap CTRL -> OFF
        rule.onNodeWithTag("extra_key_CTRL").performClick()
        rule.waitForIdle()
        assertEquals(ModifierLatchState.OFF, modifiers.ctrl)

        // Swipe up on ESC triggers secondary TILDE
        rule.onNodeWithTag("extra_key_ESC").performTouchInput {
            swipeUp(
                startY = centerY,
                endY = centerY - 120f,
                durationMillis = 80L,
            )
        }
        rule.waitForIdle()
        assertEquals(listOf(ExtraKeyId.TILDE), fired)

        // Tap FN switches to F1..F12 overlay; tapping F5 fires F5 and auto-closes FN layer
        rule.onNodeWithTag("extra_key_FN").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("extra_key_F5").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf(ExtraKeyId.TILDE, ExtraKeyId.F5), fired)
        rule.onNodeWithTag("extra_key_ESC").assertIsDisplayed()

        // Side buttons fire callbacks cleanly and expose localized accessibility labels
        rule.onNodeWithTag("extra_key_ESC").assertContentDescriptionEquals("ESC, swipe up ~")
        rule.onNodeWithTag("extra_keys_customize_btn")
            .assertContentDescriptionEquals("Customize extra keys")
            .performClick()
        rule.onNodeWithTag("extra_keys_collapse_btn")
            .assertContentDescriptionEquals("Collapse extra keys")
            .performClick()
        rule.waitForIdle()
        assertTrue(customized)
        assertTrue(collapsed)
    }

    @Test
    fun enablingAfterInitialDisabledFrameActivatesEscFnAndCtrlImmediately() {
        var enabled by mutableStateOf(false)
        var modifiers by mutableStateOf(ExtraKeyModifiers())
        val fired = mutableListOf<ExtraKeyId>()

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                AegisExtraKeysBar(
                    layout = ExtraKeyDefaults.PRESET_DEV_2ROW,
                    modifiers = modifiers,
                    onModifiersChange = { modifiers = it },
                    onKeyTriggered = { fired.add(it) },
                    enabled = enabled,
                    respectCutout = false,
                )
            }
        }

        // Frame 0 disabled: tapping keys must be a no-op
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { click() }
        rule.onNodeWithTag("extra_key_CTRL").performTouchInput { click() }
        rule.waitForIdle()
        assertTrue(fired.isEmpty())
        assertEquals(ModifierLatchState.OFF, modifiers.ctrl)

        // Transition enabled false -> true on the SAME Composable instance (RedMagic 8S Pro repro)
        rule.runOnIdle { enabled = true }
        rule.waitForIdle()

        // Touch path (pointerInput) and semantics click path must both activate immediately
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { click() }
        rule.onNodeWithTag("extra_key_CTRL").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(listOf(ExtraKeyId.ESC), fired)
        assertEquals(ModifierLatchState.LATCHED, modifiers.ctrl)

        // FN key switches to overlay and F1 fires cleanly
        rule.onNodeWithTag("extra_key_FN").performTouchInput { click() }
        rule.waitForIdle()
        rule.onNodeWithTag("extra_key_F1").assertIsDisplayed().performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(listOf(ExtraKeyId.ESC, ExtraKeyId.F1), fired)
        rule.onNodeWithTag("extra_key_ESC").assertIsDisplayed()
    }

    @Test
    fun activeIdAndModifierTransitionsUseUpdatedStateWithoutStaleClosure() {
        var activeId by mutableStateOf<Int?>(null)
        var modifiers by mutableStateOf(ExtraKeyModifiers())
        val sent = mutableListOf<Triple<Int, ExtraKeyId, ModifierLatchState>>()

        rule.setContent {
            fun handleLocalKey(keyId: ExtraKeyId) {
                val target = activeId ?: return
                sent.add(Triple(target, keyId, modifiers.ctrl))
                modifiers = modifiers.consumeLatched()
            }

            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                AegisExtraKeysBar(
                    layout = ExtraKeyDefaults.PRESET_COMPACT_1ROW,
                    modifiers = modifiers,
                    onModifiersChange = { modifiers = it },
                    onKeyTriggered = { handleLocalKey(it) },
                    enabled = activeId != null,
                    respectCutout = false,
                )
            }
        }

        // Initial activeId == null -> disabled
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { click() }
        rule.waitForIdle()
        assertTrue(sent.isEmpty())

        // Auto-attach transitions activeId null -> 1 on the SAME Composable instance
        rule.runOnIdle { activeId = 1 }
        rule.waitForIdle()

        // Tap CTRL (OFF -> LATCHED) then TAB -> callback must see activeId = 1 AND ctrl = LATCHED
        rule.onNodeWithTag("extra_key_CTRL").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(ModifierLatchState.LATCHED, modifiers.ctrl)

        rule.onNodeWithTag("extra_key_TAB").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(listOf(Triple(1, ExtraKeyId.TAB, ModifierLatchState.LATCHED)), sent)
        assertEquals(ModifierLatchState.OFF, modifiers.ctrl)

        // Switching session 1 -> 2 updates target cleanly on next tap
        rule.runOnIdle { activeId = 2 }
        rule.waitForIdle()
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(
            listOf(
                Triple(1, ExtraKeyId.TAB, ModifierLatchState.LATCHED),
                Triple(2, ExtraKeyId.ESC, ModifierLatchState.OFF),
            ),
            sent,
        )
    }

    @Test
    fun cancelledSwipeGestureResetsStateAndSubsequentTapFiresPrimaryKey() {
        var enabled by mutableStateOf(true)
        var modifiers by mutableStateOf(ExtraKeyModifiers())
        val fired = mutableListOf<ExtraKeyId>()

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                AegisExtraKeysBar(
                    layout = ExtraKeyDefaults.PRESET_DEV_2ROW,
                    modifiers = modifiers,
                    onModifiersChange = { modifiers = it },
                    onKeyTriggered = { fired.add(it) },
                    enabled = enabled,
                    respectCutout = false,
                )
            }
        }

        // Start swipe-up on ESC (secondary TILDE) then cancel mid-gesture
        rule.onNodeWithTag("extra_key_ESC").performTouchInput {
            down(center)
            moveBy(Offset(0f, -120f))
            cancel()
        }
        rule.waitForIdle()
        assertTrue("Cancelled gesture must not trigger any key", fired.isEmpty())

        // Interrupt gesture by disabling mid-touch, then releasing finger and re-enabling
        rule.onNodeWithTag("extra_key_ESC").performTouchInput {
            down(center)
            moveBy(Offset(0f, -120f))
        }
        rule.runOnIdle { enabled = false }
        rule.waitForIdle()
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { up() }
        rule.runOnIdle { enabled = true }
        rule.waitForIdle()
        assertTrue("Interrupted gesture on disable must not trigger any key", fired.isEmpty())

        // Subsequent normal tap must fire primary ESC (not stuck swipe-up TILDE)
        rule.onNodeWithTag("extra_key_ESC").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(listOf(ExtraKeyId.ESC), fired)
    }
}
