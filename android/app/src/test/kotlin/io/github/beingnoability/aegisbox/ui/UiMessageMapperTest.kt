package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.OciComposeParser
import io.github.beingnoability.aegisbox.core.ProgressEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class UiMessageMapperTest {

    private fun locateResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
            File("android/app/src/main/res"),
        )
        return candidates.firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Could not locate res dir from ${File(".").absolutePath}")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        doc.documentElement.normalize()
        val nodes = doc.getElementsByTagName("string")
        val out = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) out[name] = el.textContent
        }
        return out
    }

    @Test
    fun exitCode139Emits16KbHintOn16KbKernelAndSigsegvHintOn4KbKernel() {
        val on16k = UiMessageMapper.formatDesktopInstallFailure(139, "", pageSizeBytes = 16384L)
        assertEquals(UiText.Res(R.string.desktop_error_exit_139_16kb), on16k)

        val on4k = UiMessageMapper.formatDesktopInstallFailure(139, "Segmentation fault", pageSizeBytes = 4096L)
        assertEquals(UiText.Res(R.string.desktop_error_exit_139_sigsegv), on4k)

        val start16k = UiMessageMapper.formatDesktopStartFailure(139, "", pageSizeBytes = 16384L)
        assertEquals(UiText.Res(R.string.desktop_error_exit_139_16kb), start16k)
    }

    @Test
    fun blankTailUsesColonFreeResourceInBothLocales() {
        val noTail = UiMessageMapper.formatDesktopInstallFailure(100, "   ", pageSizeBytes = 4096L)
        assertEquals(UiText.Res(R.string.desktop_status_x11_install_failed_no_tail, 100), noTail)

        val withTail = UiMessageMapper.formatDesktopInstallFailure(100, "E: Unable to fetch", pageSizeBytes = 4096L)
        assertEquals(UiText.Res(R.string.desktop_status_x11_install_failed, 100, "E: Unable to fetch"), withTail)

        val startBlank = UiMessageMapper.formatDesktopStartFailure(1, "", pageSizeBytes = 4096L)
        assertEquals(UiText.Res(R.string.desktop_status_x11_output_empty, 1), startBlank)

        val resDir = locateResDir()
        val en = parseStrings(File(resDir, "values/strings.xml"))
        val zh = parseStrings(File(resDir, "values-b+zh+Hans/strings.xml"))

        for (key in listOf(
            "desktop_status_x11_install_failed_no_tail",
            "desktop_status_gpu_demo_install_failed_no_tail",
            "desktop_status_x11_output_empty",
        )) {
            val enVal = en.getValue(key).trim()
            val zhVal = zh.getValue(key).trim()
            assertFalse("EN $key must not end with colon: $enVal", enVal.endsWith(":") || enVal.endsWith("："))
            assertFalse("ZH $key must not end with colon: $zhVal", zhVal.endsWith(":") || zhVal.endsWith("："))
        }
    }

    @Test
    fun downloadProgressStringsContainZeroDuplicatePercentageSymbols() {
        val resDir = locateResDir()
        val en = parseStrings(File(resDir, "values/strings.xml"))
        val zh = parseStrings(File(resDir, "values-b+zh+Hans/strings.xml"))

        for (key in listOf(
            "prog_downloading_distro_pct",
            "prog_downloading_config_pct",
            "prog_downloading_layer_pct",
        )) {
            assertFalse("EN $key must not duplicate %%: ${en[key]}", en.getValue(key).contains("%%"))
            assertFalse("ZH $key must not duplicate %%: ${zh[key]}", zh.getValue(key).contains("%%"))
        }

        val (distroText, distroFrac) = UiMessageMapper.mapProgress(
            ProgressEvent.DownloadingDistro("Ubuntu 24.04", pct = 64, downloadedMb = 18.2, totalMb = 28.4)
        )
        assertEquals(UiText.Res(R.string.prog_downloading_distro_pct, "Ubuntu 24.04", 18.2, 28.4), distroText)
        assertTrue(distroFrac != null && distroFrac > 0.40f && distroFrac < 0.70f)

        val (cfgText, _) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingConfig(pct = 80, mb = 0.2))
        assertEquals(UiText.Res(R.string.prog_downloading_config_pct, 0.2), cfgText)

        val (layerText, _) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingLayer(idx = 2, total = 5, pct = 40, mb = 12.5))
        assertEquals(UiText.Res(R.string.prog_downloading_layer_pct, 2, 5, 12.5), layerText)

        val (podText, _) = UiMessageMapper.mapProgress(ProgressEvent.CreatingPod("pod_shop"))
        assertEquals(UiText.Res(R.string.prog_compose_creating_pod, "shop"), podText)
    }

    @Test
    fun localizeComposeErrorMapsSecurityValidationAndYamlSyntaxErrorsInBothLocales() {
        fun parseError(yaml: String): UiText {
            val err = runCatching { OciComposeParser.parse(yaml) }.exceptionOrNull()
                ?: error("Expected parse failure for:\n$yaml")
            return UiMessageMapper.localizeComposeError(err)
        }

        assertEquals(UiText.Res(R.string.compose_err_empty), parseError("   "))

        assertEquals(
            UiText.Res(R.string.compose_err_forbidden_directive, "privileged", "web"),
            parseError("services:\n  web:\n    image: nginx:alpine\n    privileged: true\n"),
        )
        assertEquals(
            UiText.Res(R.string.compose_err_forbidden_network_mode, "host", "web"),
            parseError("services:\n  web:\n    image: nginx:alpine\n    network_mode: host\n"),
        )
        assertEquals(
            UiText.Res(R.string.compose_err_forbidden_bind_mount, "/sdcard", "web"),
            parseError("services:\n  web:\n    image: nginx:alpine\n    volumes:\n      - /sdcard:/data\n"),
        )
        assertEquals(
            UiText.Res(R.string.compose_err_privileged_host_port, "80", "web"),
            parseError("services:\n  web:\n    image: nginx:alpine\n    ports:\n      - \"80:80\"\n"),
        )
        assertEquals(
            UiText.Res(R.string.compose_err_dup_volume_share, "shared_vol", "a", "b"),
            parseError(
                "services:\n  a:\n    image: alpine\n    volumes:\n      - shared_vol:/data\n" +
                    "  b:\n    image: alpine\n    volumes:\n      - shared_vol:/data\n",
            ),
        )
        assertEquals(
            UiText.Res(R.string.compose_err_cycle, "a"),
            parseError(
                "services:\n  a:\n    image: alpine\n    depends_on:\n      - b\n" +
                    "  b:\n    image: alpine\n    depends_on:\n      - a\n",
            ),
        )
        val syntaxUi = parseError("services:\n  web:\n    image: [unclosed\n")
        assertTrue(syntaxUi is UiText.Res && syntaxUi.resId == R.string.compose_err_yaml_syntax_line)

        val resDir = locateResDir()
        val en = parseStrings(File(resDir, "values/strings.xml"))
        val zh = parseStrings(File(resDir, "values-b+zh+Hans/strings.xml"))
        assertTrue(en.getValue("compose_err_forbidden_directive").contains("blocked by AegisBox security policy"))
        assertTrue(zh.getValue("compose_err_forbidden_directive").contains("AegisBox 安全策略"))
    }

    @Test
    fun wave3ResourcesEnforceNbspMbLocalizedExchangeBannerLxqtEstimateAndStageCounters() {
        val resDir = locateResDir()
        val en = parseStrings(File(resDir, "values/strings.xml"))
        val zh = parseStrings(File(resDir, "values-b+zh+Hans/strings.xml"))

        for (key in listOf(
            "prog_downloading_distro_pct",
            "prog_downloading_distro_mb",
            "prog_downloading_config_pct",
            "prog_downloading_config_mb",
            "prog_downloading_layer_pct",
            "prog_downloading_layer_mb",
            "prog_pulled_image",
            "msg_backup_exporting",
            "msg_backup_restoring",
        )) {
            assertTrue("EN $key must use non-breaking space before MB", en.getValue(key).contains("\u00A0MB"))
            assertTrue("ZH $key must use non-breaking space before MB", zh.getValue(key).contains("\u00A0MB"))
        }

        assertTrue("EN de_desc_lxqt should reflect ~350 MB", en.getValue("de_desc_lxqt").contains("~350 MB"))
        assertTrue("ZH de_desc_lxqt should reflect 约 350 MB", zh.getValue("de_desc_lxqt").contains("约 350 MB"))

        val enExchange = String.format(
            en.getValue("msg_exchange_copied").replace("\\\"", "\""),
            "notes.txt",
            "1.5 KB",
            "ubuntu-dev",
        )
        val zhExchange = String.format(zh.getValue("msg_exchange_copied"), "notes.txt", "1.5 KB", "ubuntu-dev")
        assertEquals("Sent \"notes.txt\" (1.5 KB) to \"ubuntu-dev\" ~/Exchange", enExchange)
        assertEquals("已将“notes.txt”（1.5 KB）发送至“ubuntu-dev”~/Exchange", zhExchange)

        assertEquals(
            "[ubuntu-dev] UID 60001",
            String.format(en.getValue("terminal_connecting_banner"), "ubuntu-dev", 60001),
        )
        assertEquals(
            "已连接 ubuntu-dev (UID 60001)",
            String.format(zh.getValue("terminal_connecting_banner"), "ubuntu-dev", 60001),
        )

        assertEquals(
            UiText.Res(R.string.de_stage_downloading),
            UiMessageMapper.desktopInstallStageLabel(DesktopInstallStage.DOWNLOADING, 0),
        )
        assertEquals(
            UiText.Res(R.string.de_stage_downloading_count, 142),
            UiMessageMapper.desktopInstallStageLabel(DesktopInstallStage.DOWNLOADING, 142),
        )
        assertEquals(
            UiText.Res(R.string.de_stage_installing_count, 88),
            UiMessageMapper.desktopInstallStageLabel(DesktopInstallStage.INSTALLING, 88),
        )
        assertEquals(
            UiText.Res(R.string.de_stage_configuring_count, 12),
            UiMessageMapper.desktopInstallStageLabel(DesktopInstallStage.CONFIGURING, 12),
        )
    }
}
