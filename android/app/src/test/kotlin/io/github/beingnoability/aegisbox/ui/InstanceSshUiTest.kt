package io.github.beingnoability.aegisbox.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.SshKeyTools
import io.github.beingnoability.aegisbox.ui.linux.InstanceSshSheet
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class InstanceSshUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun sampleConfig(ssh: InstanceSshConfig = InstanceSshConfig()): InstanceConfig = InstanceConfig(
        id = 1,
        name = "ubuntu-dev",
        distro = "Ubuntu 24.04.5 LTS",
        sizeGb = 16,
        distroId = DistroMirrorCatalog.DISTRO_UBUNTU,
        ssh = ssh,
    )

    @Test
    fun sshSheet_validatesPortShowsLanWarningRejectsBadKeyAndOpensOneTimePrivateKeyDialog() {
        var probed = false
        var savedConfig: InstanceSshConfig? = null
        val generatedKey = SshKeyTools.generateEcdsaP256KeyPair("ui-test")

        rule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                    Box(modifier = Modifier.width(360.dp)) {
                        InstanceSshSheet(
                            cfg = sampleConfig(),
                            liveState = InstanceSshLiveState(installed = false, running = false),
                            isHostRunning = true,
                            isHostFrozen = false,
                            usedPorts = setOf(2299),
                            onProbe = { probed = true },
                            onGenerateKeyPair = { generatedKey },
                            onSaveAndApply = { savedConfig = it },
                            onStopSsh = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }

        rule.waitForIdle()
        assertTrue("Active running host should probe SSH state on open", probed)

        // Enable SSH toggle works
        rule.onNodeWithTag("ssh_enable_switch").performScrollTo().performClick()

        // Port range validation (<1024) disables CTA and shows error
        rule.onNodeWithTag("ssh_port_input").performScrollTo().performTextInput("80")
        rule.onNodeWithTag("ssh_port_error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ssh_primary_cta_btn").assertIsDisplayed().assertIsNotEnabled()

        // Port collision (2299) shows collision error and disables CTA
        rule.onNodeWithTag("ssh_port_input").performScrollTo().performTextReplacement("2299")
        rule.onNodeWithTag("ssh_port_error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ssh_primary_cta_btn").assertIsDisplayed().assertIsNotEnabled()

        // Valid port clears error and updates Quick Connect adb forward command without clipping
        rule.onNodeWithTag("ssh_port_input").performScrollTo().performTextReplacement("2240")
        rule.onNodeWithTag("ssh_port_error").assertDoesNotExist()
        val usbBounds = rule.onNodeWithTag("ssh_cmd_usb").performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("USB command right edge ${usbBounds.right} must fit inside 360dp", usbBounds.right <= 360.dp)
        rule.onNodeWithText("adb forward tcp:2240 tcp:2240 && ssh -p 2240 aegis@127.0.0.1").assertIsDisplayed()

        // LAN warning & LAN command are hidden by default and appear ONLY when bindLan toggled ON
        rule.onNodeWithTag("ssh_bind_lan_warning").assertDoesNotExist()
        rule.onNodeWithTag("ssh_cmd_lan").assertDoesNotExist()
        rule.onNodeWithTag("ssh_bind_lan_switch").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_bind_lan_warning").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ssh_cmd_lan").performScrollTo().assertIsDisplayed()

        // Invalid pasted key with prefix option shows error
        rule.onNodeWithTag("ssh_add_key_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_paste_key_input").performScrollTo().performTextInput("command=\"id\" ssh-ed25519 AAAA")
        rule.onNodeWithTag("ssh_paste_key_save_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_paste_key_error").performScrollTo().assertIsDisplayed()

        // Cancel paste, then Generate Key Pair -> adds key & opens one-time private key dialog
        rule.onNodeWithTag("ssh_paste_key_cancel_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_generate_key_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_private_key_dialog").assertIsDisplayed()

        // Copy Private Key marks clipboard EXTRA_IS_SENSITIVE = true
        rule.onNodeWithTag("ssh_private_key_copy_btn").performClick()
        val cm = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        assertNotNull(clip)
        assertTrue(clip!!.getItemAt(0).text.toString().contains("BEGIN OPENSSH PRIVATE KEY"))
        assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)

        // Closing one-time dialog dismisses it and leaves generated public key in draft
        rule.onNodeWithTag("ssh_private_key_close_btn").performClick()
        rule.onNodeWithTag("ssh_private_key_dialog").assertDoesNotExist()

        // Save & Apply submits expected InstanceSshConfig (pinned CTA visible without scrolling)
        rule.onNodeWithTag("ssh_primary_cta_btn").assertIsDisplayed().assertIsEnabled().performClick()
        val saved = checkNotNull(savedConfig)
        assertEquals(true, saved.enabled)
        assertEquals(2240, saved.port)
        assertEquals(true, saved.bindLan)
        assertEquals(listOf(generatedKey.publicKeyLine), saved.authorizedKeys)
    }

    @Test
    fun sshSheet_skipsProbeWhenHostIsFrozenAndDisablesCtaDuringMaintenance() {
        var probed = false
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                InstanceSshSheet(
                    cfg = sampleConfig(InstanceSshConfig(enabled = true)),
                    liveState = InstanceSshLiveState(installed = true, running = false),
                    isHostRunning = true,
                    isHostFrozen = true,
                    maintenanceBusy = true,
                    onProbe = { probed = true },
                    onSaveAndApply = {},
                    onStopSsh = {},
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
        assertFalse("Frozen host must NOT call onProbe()", probed)
        rule.onNodeWithTag("ssh_primary_cta_btn").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun sshSheet_clearsStaleNoKeysValidationErrorImmediatelyOnGenerateKeyPair() {
        val generatedKey = SshKeyTools.generateEcdsaP256KeyPair("clear-gen")
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                InstanceSshSheet(
                    cfg = sampleConfig(InstanceSshConfig(enabled = true, authorizedKeys = emptyList())),
                    liveState = InstanceSshLiveState(
                        installed = true,
                        running = false,
                        lastError = InstanceSshController.ERR_CODE_NO_KEYS,
                    ),
                    isHostRunning = true,
                    onGenerateKeyPair = { generatedKey },
                    onSaveAndApply = {},
                    onStopSsh = {},
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("ssh_live_error").assertIsDisplayed()
        rule.onNodeWithTag("ssh_generate_key_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_private_key_close_btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ssh_live_error").assertDoesNotExist()
    }

    @Test
    fun sshSheet_clearsStaleNoKeysValidationErrorImmediatelyOnAddPastedKey() {
        val validKey = SshKeyTools.generateEcdsaP256KeyPair("clear-add").publicKeyLine
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                InstanceSshSheet(
                    cfg = sampleConfig(InstanceSshConfig(enabled = true, authorizedKeys = emptyList())),
                    liveState = InstanceSshLiveState(
                        installed = true,
                        running = false,
                        lastError = InstanceSshController.ERR_CODE_NO_KEYS,
                    ),
                    isHostRunning = true,
                    onSaveAndApply = {},
                    onStopSsh = {},
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("ssh_live_error").assertIsDisplayed()
        rule.onNodeWithTag("ssh_add_key_btn").performScrollTo().performClick()
        rule.onNodeWithTag("ssh_paste_key_input").performScrollTo().performTextInput(validKey)
        rule.onNodeWithTag("ssh_paste_key_save_btn").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ssh_live_error").assertDoesNotExist()
    }

    @Test
    fun sshSheet_showsInlineSavedFeedbackWhenSavedSeqAdvancesAndClearsOnDraftEdit() {
        var liveState by mutableStateOf(InstanceSshLiveState(savedSeq = 1L))
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                InstanceSshSheet(
                    cfg = sampleConfig(InstanceSshConfig(enabled = false)),
                    liveState = liveState,
                    isHostRunning = false,
                    onSaveAndApply = { liveState = liveState.copy(savedSeq = liveState.savedSeq + 1L) },
                    onStopSsh = {},
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("ssh_saved_feedback").assertDoesNotExist()
        rule.onNodeWithTag("ssh_primary_cta_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ssh_saved_feedback").assertIsDisplayed()
        rule.onNodeWithTag("ssh_enable_switch").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ssh_saved_feedback").assertDoesNotExist()
    }

    @Test
    fun sshSheet_showsOffWhenDisabledEvenIfNotInstalledAndNotInstalledWhenEnabledWithKey() {
        val key = SshKeyTools.generateEcdsaP256KeyPair("pill-sync").publicKeyLine
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                InstanceSshSheet(
                    cfg = sampleConfig(InstanceSshConfig(enabled = false, authorizedKeys = listOf(key))),
                    liveState = InstanceSshLiveState(installed = false, running = false),
                    isHostRunning = true,
                    onSaveAndApply = {},
                    onStopSsh = {},
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Off").assertIsDisplayed()
        rule.onNodeWithTag("ssh_enable_switch").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Not installed").assertIsDisplayed()
    }
}
