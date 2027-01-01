package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestScriptsTest {

    private fun allScripts(): List<String> = listOf(
        GuestScripts.checkX11DesktopInstalledScript(),
        GuestScripts.installX11DesktopScript(),
        GuestScripts.startX11DesktopScript(),
        GuestScripts.install3dGpuDemoScript(),
        GuestScripts.run3dGpuDemoScript(),
        GuestScripts.audioSmokeTestScript(),
    ) + GuestScripts.isolationSelfCheckSpecs().map { it.command }

    @Test
    fun zeroScriptsReferenceForbiddenSdcardPath() {
        for (script in allScripts()) {
            assertFalse("Forbidden /sdcard reference found in script: $script", script.contains("/sdcard", ignoreCase = true))
        }
    }

    @Test
    fun zeroScriptsReferenceRetiredXvfbServer() {
        for (script in allScripts()) {
            assertFalse("Retired Xvfb reference found in script: $script", script.contains("xvfb", ignoreCase = true))
        }
    }

    @Test
    fun zeroScriptsReferenceKernelSuModulesOrSepolicy() {
        for (script in allScripts()) {
            assertFalse(script.contains("/data/adb/modules"))
            assertFalse(script.contains("sepolicy.rule"))
        }
    }

    @Test
    fun desktopStartScriptUsesXlorieDisplayZeroAndSysvShmPreload() {
        val start = GuestScripts.startX11DesktopScript()
        assertTrue(start.contains("export DISPLAY=:0"))
        assertTrue(start.contains("libaegis-sysvshm.so"))
        assertTrue(start.contains("X11_DESKTOP_LAUNCHED"))
        assertTrue(start.contains("openbox"))
    }

    @Test
    fun desktopScriptsUseCalmMatteGraphitePaletteWithZeroXclockOrCyberpunkColors() {
        val check = GuestScripts.checkX11DesktopInstalledScript()
        val install = GuestScripts.installX11DesktopScript()
        val start = GuestScripts.startX11DesktopScript()

        assertTrue(check.contains("command -v openbox"))
        assertTrue(check.contains("command -v xterm"))
        assertTrue(check.contains("xfce4-terminal"))

        for (script in listOf(check, install, start)) {
            assertFalse("Legacy neon xclock must not appear in desktop scripts", script.contains("xclock", ignoreCase = true))
            assertFalse("Retired Xvfb must not appear in desktop scripts", script.contains("xvfb", ignoreCase = true))
            assertFalse("Forbidden /sdcard must not appear in desktop scripts", script.contains("/sdcard", ignoreCase = true))
        }

        assertTrue(install.contains("openbox"))
        assertTrue(install.contains("xterm"))
        assertTrue(install.contains("xsetroot"))

        assertTrue(start.contains("#1A1D21"))
        assertTrue(start.contains("#121417"))
        assertTrue(start.contains("#E5E7EB"))
        assertTrue(start.contains("#7FA7D6"))
        assertTrue(start.contains("-fa Monospace -fs 11"))
        assertFalse("Old navy #101d2e must be replaced", start.contains("#101d2e", ignoreCase = true))
        assertFalse("Old hacker green #d1fae5 must be replaced", start.contains("#d1fae5", ignoreCase = true))
    }

    @Test
    fun audioSmokeTestUsesAuthenticatedTokenAndHostPulseSocket() {
        val audio = GuestScripts.audioSmokeTestScript()
        assertTrue(audio.contains("/run/aegis/host/pulse.sock"))
        assertTrue(audio.contains("\$AEGIS_AUDIO_TOKEN"))
        assertTrue(audio.contains("AUDIO_SENT"))
    }

    @Test
    fun isolationSelfCheckCoversCoreSecurityRedLines() {
        val specs = GuestScripts.isolationSelfCheckSpecs()
        assertTrue(specs.size >= 12)
        val uidSpec = specs.first { !it.laneB && it.title.contains("UID") }
        assertTrue("Lane A UID check must reflect 8000+ range", uidSpec.title.contains("8000+"))
        assertTrue("Lane A UID check must validate >= 8000", uidSpec.command.contains("8000"))
        assertTrue(specs.any { it.command.contains("mknod") && it.laneB })
        assertTrue(specs.any { it.command.contains("kill -9 1") && it.laneB })
        assertTrue(specs.any { it.command.contains("/etc/resolv.conf") && !it.laneB })
        assertTrue(specs.all { it.title.isNotBlank() && it.command.isNotBlank() })
    }
}
