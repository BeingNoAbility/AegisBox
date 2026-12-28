package com.aegisbox.app.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestScriptsTest {

    private fun allScripts(): List<String> = listOf(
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
        assertTrue(specs.any { it.command.contains("mknod") && it.laneB })
        assertTrue(specs.any { it.command.contains("kill -9 1") && it.laneB })
        assertTrue(specs.any { it.command.contains("/etc/resolv.conf") && !it.laneB })
        assertTrue(specs.all { it.title.isNotBlank() && it.command.isNotBlank() })
    }
}
