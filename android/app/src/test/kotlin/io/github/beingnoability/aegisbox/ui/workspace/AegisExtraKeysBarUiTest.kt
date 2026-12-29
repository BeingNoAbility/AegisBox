package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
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

        // Side buttons fire callbacks cleanly
        rule.onNodeWithTag("extra_keys_customize_btn").performClick()
        rule.onNodeWithTag("extra_keys_collapse_btn").performClick()
        rule.waitForIdle()
        assertTrue(customized)
        assertTrue(collapsed)
    }
}
