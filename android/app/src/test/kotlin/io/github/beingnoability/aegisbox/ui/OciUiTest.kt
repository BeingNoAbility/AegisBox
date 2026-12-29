package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.ui.linux.ExchangeExportPickerDialog
import io.github.beingnoability.aegisbox.ui.oci.ComposeEditorScreen
import io.github.beingnoability.aegisbox.ui.oci.OciContainerDetailScreen
import io.github.beingnoability.aegisbox.ui.oci.OciContainerFormScreen
import io.github.beingnoability.aegisbox.ui.oci.OciImageCard
import io.github.beingnoability.aegisbox.ui.oci.OciPortsSection
import io.github.beingnoability.aegisbox.ui.oci.PortRowDraft
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OciUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun imageWithLayers(id: String, ref: String, count: Int) = OciImageRecord(
        id = id,
        reference = ref,
        arch = "arm64",
        configDigest = "sha256:cfg_$id",
        layerDigests = (1..count).map { "sha256:l$it" },
        entrypoint = emptyList(),
        cmd = listOf("/bin/sh"),
        env = emptyList(),
        workingDir = "/",
        user = "",
        exposedPorts = emptyList(),
        totalBytes = 8L * 1024 * 1024,
    )

    @Test
    fun addPortAutoIncrementsHostPortAndStripsNonDigits() {
        var latestPorts: List<PortRowDraft> = emptyList()
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                var rows by remember { mutableStateOf(listOf(PortRowDraft("18080", "80", "tcp", false))) }
                latestPorts = rows
                OciPortsSection(
                    portRows = rows,
                    lanRiskAcknowledged = false,
                    onPortRowsChanged = {
                        rows = it
                        latestPorts = it
                    },
                    onLanRiskAcknowledgedChanged = {},
                )
            }
        }

        rule.onNodeWithTag("oci_form_add_port_btn").performClick()
        rule.waitForIdle()
        assertEquals(2, latestPorts.size)
        assertEquals("18081", latestPorts[1].hostPort)

        rule.onNodeWithTag("oci_form_add_port_btn").performClick()
        rule.waitForIdle()
        assertEquals(3, latestPorts.size)
        assertEquals("18082", latestPorts[2].hostPort)

        // Non-digit characters must be stripped from host & container port inputs
        rule.onNodeWithTag("oci_form_host_port_0").performTextReplacement("19a0b8c5")
        rule.onNodeWithTag("oci_form_container_port_0").performTextReplacement("8x0y8z0")
        rule.waitForIdle()
        assertEquals("19085", latestPorts[0].hostPort)
        assertEquals("8080", latestPorts[0].containerPort)
    }

    @Test
    fun ociImageCardPluralizesSingleVsMultipleLayers() {
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.LIGHT) {
                Column {
                    OciImageCard(
                        image = imageWithLayers("one", "alpine:3.21", 1),
                        referencingCount = 0,
                        daemonConnected = true,
                        busy = false,
                        onRun = {},
                        onDelete = {},
                    )
                    OciImageCard(
                        image = imageWithLayers("two", "nginx:alpine", 2),
                        referencingCount = 0,
                        daemonConnected = true,
                        busy = false,
                        onRun = {},
                        onDelete = {},
                    )
                }
            }
        }

        rule.onNodeWithText("linux/arm64 · 1 layer · 8.0 MB").assertIsDisplayed()
        rule.onNodeWithText("linux/arm64 · 2 layers · 8.0 MB").assertIsDisplayed()
    }

    @Test
    fun composeEditorPreviewShowsSpacedSeparatorSingularPluralAndPerServiceSummary() {
        val yaml = """
            name: demo-stack
            services:
              web:
                image: nginx:alpine
                ports:
                  - "18080:80"
                environment:
                  API_SECRET: "super-secret-value-do-not-display"
                healthcheck:
                  tcp_port: 80
                  interval: 10s
                  timeout: 3s
                  retries: 3
        """.trimIndent()

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                ComposeEditorScreen(
                    initialYaml = yaml,
                    daemonConnected = true,
                    deployInProgress = false,
                    onBack = {},
                    onReadYamlUri = { _, _ -> },
                    onDeploy = {},
                    onCancelDeploy = {},
                )
            }
        }

        rule.onNodeWithTag("compose_preview_summary")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("1 service: web · Encrypted secrets: 1", substring = true)

        rule.onNodeWithTag("compose_preview_svc_web")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("nginx:alpine", substring = true)
            .assertTextContains("18080:80", substring = true)
            .assertTextContains("Healthcheck :80", substring = true)
            .assertTextContains("Secrets: API_SECRET", substring = true)

        // Secret value MUST never leak into preview summary or per-service preview lines
        val summaryText = rule.onNodeWithTag("compose_preview_summary")
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString(" ") { it.text }
        val svcText = rule.onNodeWithTag("compose_preview_svc_web")
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString(" ") { it.text }
        assertEquals(false, summaryText.contains("super-secret-value-do-not-display"))
        assertEquals(false, svcText.contains("super-secret-value-do-not-display"))
    }

    @Test
    fun stoppedOciContainerDetailHidesBrowserHintAndStripsPodPrefix() {
        val ct = OciContainerConfig(
            id = 105,
            name = "web-1",
            imageRef = "nginx:alpine",
            sizeGb = 2,
            ociUidBase = 200_008_000,
            ports = listOf(OciPortConfig(18080, 80, "tcp", false)),
            podId = "pod_web_cache",
            serviceName = "web",
        )
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                OciContainerDetailScreen(
                    ct = ct,
                    live = null,
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onStart = {},
                    onRestart = {},
                    onStop = {},
                    onShell = {},
                    onLogs = {},
                    onEdit = {},
                    onTrim = {},
                    onDelete = {},
                )
            }
        }

        rule.onNodeWithText("Tap a TCP port chip to open in browser").assertDoesNotExist()
        rule.onNodeWithText("Pod: web_cache (web)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun exchangeExportPickerAndSettingsLanguageSelectorInvokeCallbacks() {
        var pickedFile: String? = null
        var selectedLang: AppLanguageMode? = null
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                SettingsTab(
                    state = AegisUiState(appLanguageMode = AppLanguageMode.SYSTEM),
                    onSetAppLanguage = { selectedLang = it },
                    onSetVpnProxyMode = {},
                    onSetScreenOffFreezeDelay = {},
                    onToggleBootAutoStart = {},
                    onResetBootBreaker = {},
                    onImportDriver = {},
                    onDeleteDriver = {},
                    onOpenRegistries = {},
                    onOpenDiagnostics = {},
                    onTracelessUninstall = {},
                )
                ExchangeExportPickerDialog(
                    files = listOf(
                        ExchangeFileEntry("report.txt", 2048L, 1700000000L),
                        ExchangeFileEntry("tiny.txt", 22L, 1700000001L),
                    ),
                    loading = false,
                    error = null,
                    onRefresh = {},
                    onSelectFile = { pickedFile = it.name },
                    onDismiss = {},
                )
            }
        }

        rule.onNodeWithText("2.0 KB").assertIsDisplayed()
        rule.onNodeWithText("22 B").assertIsDisplayed()
        rule.onNodeWithTag("exchange_export_item_report.txt").assertIsDisplayed().performClick()
        assertEquals("report.txt", pickedFile)
        rule.onNodeWithTag("settings_lang_zh").performClick()
        assertEquals(AppLanguageMode.SIMPLIFIED_CHINESE, selectedLang)
    }

    @Test
    fun ociContainerFormShowsStickyLocalizedPortValidationErrorAndClearsOnEdit() {
        var submitted = 0
        val img = imageWithLayers("web", "nginx:alpine", 1).copy(exposedPorts = listOf(80))
        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                OciContainerFormScreen(
                    image = img,
                    existing = null,
                    existingSecrets = emptyMap(),
                    secretsLoadError = null,
                    volumes = emptyList(),
                    allImages = listOf(img),
                    daemonConnected = true,
                    onBack = {},
                    onCreateAndRun = { submitted++ },
                    onSaveEdit = { _, _, _ -> },
                    onRecreateRootfs = { _, _, _ -> },
                )
            }
        }

        // Replace host port with privileged port 80 (< 1024) and tap Create & Run
        rule.onNodeWithTag("oci_form_host_port_0").performScrollTo().performTextReplacement("80")
        rule.onNodeWithTag("oci_form_submit_primary").performClick()
        rule.waitForIdle()

        assertEquals(0, submitted)
        // Sticky error banner sits directly above bottomBar — visible WITHOUT scrolling!
        rule.onNodeWithTag("oci_form_validation_error")
            .assertIsDisplayed()
            .assertTextContains("1024–65535", substring = true)

        // Fixing the port auto-clears the validation banner
        rule.onNodeWithTag("oci_form_host_port_0").performScrollTo().performTextReplacement("18080")
        rule.waitForIdle()
        rule.onNodeWithTag("oci_form_validation_error").assertDoesNotExist()
    }
}
