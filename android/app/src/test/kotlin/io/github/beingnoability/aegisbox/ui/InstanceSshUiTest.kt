package io.github.beingnoability.aegisbox.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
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
        rule.onNodeWithTag("ssh_primary_cta_btn").performScrollTo().assertIsNotEnabled()

        // Port collision (2299) shows collision error and disables CTA
        rule.onNodeWithTag("ssh_port_input").performScrollTo().performTextReplacement("2299")
        rule.onNodeWithTag("ssh_port_error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ssh_primary_cta_btn").performScrollTo().assertIsNotEnabled()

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

        // Save & Apply submits expected InstanceSshConfig
        rule.onNodeWithTag("ssh_primary_cta_btn").performScrollTo().assertIsEnabled().performClick()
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
        rule.onNodeWithTag("ssh_primary_cta_btn").performScrollTo().assertIsNotEnabled()
    }
}
