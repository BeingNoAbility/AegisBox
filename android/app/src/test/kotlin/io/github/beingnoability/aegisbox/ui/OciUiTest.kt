package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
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
import io.github.beingnoability.aegisbox.ui.oci.PullOciImageDialog
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.settings.SystemDiagnosticsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.SingleRunningTerminalAutoAttachEffect
import io.github.beingnoability.aegisbox.ui.workspace.resolveSingleRunningLinuxHostId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun composeEditorKeepsPreviewSummaryVisibleAboveFoldFor25LineYaml() {
        val longYaml = """
            name: multi-tier-stack
            services:
              db:
                image: postgres:16-alpine
                environment:
                  POSTGRES_USER: aegis
                  POSTGRES_DB: appdb
                  POSTGRES_PASSWORD: secret-password
                volumes:
                  - pg_data:/var/lib/postgresql/data
                healthcheck:
                  tcp_port: 5432
                  interval: 5s
                  timeout: 2s
                  retries: 3
              cache:
                image: redis:7-alpine
                healthcheck:
                  tcp_port: 6379
                  interval: 5s
                  timeout: 2s
                  retries: 3
              web:
                image: nginx:alpine
                ports:
                  - "18080:80"
                depends_on:
                  - db
                  - cache
            volumes:
              pg_data: {}
        """.trimIndent()
        assertTrue("Expected >= 25 lines in test YAML", longYaml.lines().size >= 25)

        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    ComposeEditorScreen(
                        initialYaml = longYaml,
                        daemonConnected = true,
                        deployInProgress = false,
                        onBack = {},
                        onReadYamlUri = { _, _ -> },
                        onDeploy = {},
                        onCancelDeploy = {},
                    )
                }
            }
        }

        // Preview summary MUST be visible above the fold WITHOUT scrolling!
        val summaryBounds = rule.onNodeWithTag("compose_preview_summary")
            .assertIsDisplayed()
            .assertTextContains("3 services", substring = true)
            .getUnclippedBoundsInRoot()
        val deployBounds = rule.onNodeWithTag("compose_deploy_btn")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Preview summary top (${summaryBounds.top}) must sit above bottom Deploy bar (${deployBounds.top})",
            summaryBounds.top < deployBounds.top,
        )
    }

    @Test
    fun systemDiagnosticsCopyTogglesCopiedFeedbackEmitsSnackbarAndReverts() {
        val messages = mutableListOf<String>()
        val probe = JSONObject()
            .put("selinux_enforcing", true)
            .put("page_size", 4096L)
            .put("security_tier", "L2")
            .put("kernel_release", "6.6.66-android15")

        rule.setContent {
            AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                SystemDiagnosticsScreen(
                    state = AegisUiState(daemonConnected = true, probeJson = probe),
                    onBack = {},
                    onRunSelfTest = {},
                    onLaunch3dGpuDemo = {},
                    onTestAudioBridge = {},
                    onShowMessage = { messages.add(it) },
                )
            }
        }

        rule.onNodeWithTag("diag_copy_raw_json_btn")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("Copy")
            .performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("diag_copy_raw_json_btn").assertTextContains("Copied")
        assertEquals(listOf("Copied kernel diagnostics JSON"), messages)

        rule.mainClock.advanceTimeBy(2_100L)
        rule.waitForIdle()
        rule.onNodeWithTag("diag_copy_raw_json_btn").assertTextContains("Copy")
    }

    @Test
    fun pullOciImageDialogSubmitsAsciiRefAndNbspMbNeverWrapsAloneAt130Font() {
        var pulledRef: String? = null
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = AegisThemeMode.DARK) {
                    Box(Modifier.fillMaxSize()) {
                        AegisMainScaffold(
                            selectedTab = 0,
                            daemonConnected = true,
                            busy = true,
                            busyProgress = 0.64f,
                            busyLabel = UiText.Res(R.string.prog_downloading_distro_pct, "Ubuntu 24.04", 18.2, 28.4),
                            canCancelBusy = true,
                            onSelectTab = {},
                            onConnect = {},
                            onOpenHostOverview = {},
                            onCancelBusy = {},
                        ) {}
                        PullOciImageDialog(onDismiss = {}, onPull = { pulledRef = it })
                    }
                }
            }
        }

        val labelNode = rule.onNodeWithTag("busy_progress_label").fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val ok = labelNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for busy_progress_label", ok && layouts.isNotEmpty())
        val layout = layouts.first()
        val fullText = layout.layoutInput.text.text
        val lastLineStart = layout.getLineStart(layout.lineCount - 1)
        val lastLineEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        val lastLineText = fullText.substring(lastLineStart, lastLineEnd).trim()
        assertFalse("MB) must never orphan alone on final line (got '$lastLineText')", lastLineText == "MB)")

        rule.onNodeWithTag("oci_pull_ref_input").assertIsDisplayed().performTextReplacement("alpine:3.21")
        rule.onNodeWithText("Pull Image").performClick()
        assertEquals("alpine:3.21", pulledRef)

        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals(
            "Sent \"notes.txt\" (1.5 KB) to \"ubuntu-dev\" ~/Exchange",
            ctx.getString(R.string.msg_exchange_copied, "notes.txt", "1.5 KB", "ubuntu-dev"),
        )
    }

    @Test
    fun singleRunningLinuxHostAutoAttachesTerminalAndRespectsManualClose() {
        fun live(id: Int, state: String, isOci: Boolean = false) = LiveInstanceStatus(
            id = id,
            name = "host-$id",
            state = state,
            laneAUid = if (isOci) 200_008_000 else 60000 + id,
            securityTier = "L2",
            leaderPid = 100 + id,
            taskCount = 1,
            memoryBytes = 64L * 1024 * 1024,
            isOci = isOci,
        )
        val cfg1 = InstanceConfig(id = 1, name = "ubuntu", distro = "Ubuntu 24.04", sizeGb = 16)
        assertEquals(
            1,
            resolveSingleRunningLinuxHostId(
                mapOf(1 to live(1, "Running"), 2 to live(2, "Frozen"), 101 to live(101, "Running", isOci = true)),
                listOf(cfg1),
            ),
        )
        assertNull(resolveSingleRunningLinuxHostId(mapOf(1 to live(1, "Stopped"))))
        assertNull(resolveSingleRunningLinuxHostId(mapOf(1 to live(1, "Running"), 2 to live(2, "Running"))))

        val workspaceMode = mutableStateOf(1) // Start on Desktop
        val activePtyId = mutableStateOf<Int?>(null)
        val attachedIds = mutableListOf<Int>()

        rule.setContent {
            SingleRunningTerminalAutoAttachEffect(
                daemonConnected = true,
                workspaceMode = workspaceMode.value,
                activePtyInstanceId = activePtyId.value,
                singleRunningLinuxId = 1,
                onAutoAttach = { id ->
                    attachedIds.add(id)
                    activePtyId.value = id
                },
            )
        }
        rule.waitForIdle()
        assertEquals(emptyList<Int>(), attachedIds)

        // Switching Desktop (1) -> Terminal (0) attaches single running host in 0 extra taps!
        rule.runOnIdle { workspaceMode.value = 0 }
        rule.waitForIdle()
        assertEquals(listOf(1), attachedIds)

        // Manually closing tab (activePtyId -> null) while still in Terminal MUST NOT re-attach!
        rule.runOnIdle { activePtyId.value = null }
        rule.waitForIdle()
        assertEquals(listOf(1), attachedIds)

        // Switching back to Desktop (1) then Terminal (0) auto-attaches again cleanly!
        rule.runOnIdle { workspaceMode.value = 1 }
        rule.waitForIdle()
        rule.runOnIdle { workspaceMode.value = 0 }
        rule.waitForIdle()
        assertEquals(listOf(1, 1), attachedIds)
    }
}
