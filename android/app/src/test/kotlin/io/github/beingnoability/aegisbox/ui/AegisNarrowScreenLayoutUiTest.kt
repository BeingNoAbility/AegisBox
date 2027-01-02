package io.github.beingnoability.aegisbox.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.ui.components.HostOverviewSheet
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.linux.LinuxInstanceCard
import io.github.beingnoability.aegisbox.ui.linux.LinuxTab
import io.github.beingnoability.aegisbox.ui.oci.ContainersTab
import io.github.beingnoability.aegisbox.ui.oci.OciContainerCard
import io.github.beingnoability.aegisbox.ui.settings.GraphicsDriversSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.InputSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.PowerSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.RegistrySettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.settings.SystemDiagnosticsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopFpsOverlayPill
import io.github.beingnoability.aegisbox.ui.workspace.DesktopPreWarmOverlay
import org.json.JSONObject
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
class AegisNarrowScreenLayoutUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun setNarrowContent(
        themeMode: AegisThemeMode = AegisThemeMode.DARK,
        content: @Composable () -> Unit,
    ) {
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.3f),
            ) {
                AegisBoxTheme(themeMode = themeMode) {
                    Box(modifier = Modifier.fillMaxSize().testTag("narrow_viewport")) {
                        content()
                    }
                }
            }
        }
    }

    private fun assertSingleLineText(tag: String) {
        val node = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult]
        val ok = action.action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for $tag", ok && layouts.isNotEmpty())
        assertEquals("Title $tag must stay strictly single-line at 360dp / 1.3x", 1, layouts.first().lineCount)
    }

    @Test
    fun bottomNavigationBarRendersAllFourTabsInside360dpAt130PercentFont() {
        setNarrowContent {
            val snackbar = remember { SnackbarHostState() }
            AegisMainScaffold(
                selectedTab = 0,
                daemonConnected = true,
                busy = false,
                snackbarHostState = snackbar,
                onSelectTab = {},
                onConnect = {},
                onOpenHostOverview = {},
            ) {}
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertTrue("Root width should be <= 361dp (was ${rootBounds.right - rootBounds.left})", (rootBounds.right - rootBounds.left) <= 361.dp)

        listOf("nav_tab_0", "nav_tab_1", "nav_tab_2", "nav_tab_3").forEach { tag ->
            val bounds = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag left ${bounds.left} must be >= root left ${rootBounds.left}", bounds.left >= rootBounds.left - 1.dp)
            assertTrue("$tag right ${bounds.right} must be <= root right ${rootBounds.right}", bounds.right <= rootBounds.right + 1.dp)
            assertTrue("$tag must have positive width", (bounds.right - bounds.left) > 40.dp)
        }
        rule.onNodeWithText("Linux").assertIsDisplayed()
        rule.onNodeWithText("Containers").assertIsDisplayed()
        rule.onNodeWithText("Workspace").assertIsDisplayed()
        rule.onNodeWithText("Settings").assertIsDisplayed()
    }

    @Test
    fun linuxInstanceCardKeepsSingleLineTitleAndFitsInside360dp() {
        val longName = "web-cache-redis-production-cluster-01"
        val cfg = InstanceConfig(id = 1, name = longName, distro = "Ubuntu 24.04", sizeGb = 16, hasCheckpoint = true)
        val live = LiveInstanceStatus(
            id = 1,
            name = longName,
            state = "Running",
            laneAUid = 8001,
            securityTier = "L2",
            leaderPid = 1234,
            taskCount = 12,
            memoryBytes = 256L * 1024 * 1024,
            gpuModeActive = "track1_adreno_turnip",
        )
        setNarrowContent {
            LinuxInstanceCard(
                cfg = cfg,
                live = live,
                daemonConnected = true,
                busy = false,
                onStart = {},
                onStop = {},
                onDesktop = {},
                onTerminal = {},
                onOpenDetails = {},
                onSendFile = {},
                onToggleFreeze = {},
                onDelete = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertSingleLineText("linux_card_title_1")

        val moreBounds = rule.onNodeWithTag("linux_card_more_1").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Overflow button right ${moreBounds.right} exceeds 360dp root ${rootBounds.right}", moreBounds.right <= rootBounds.right + 1.dp)

        val desktopBounds = rule.onNodeWithTag("linux_card_desktop_1").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Desktop button right ${desktopBounds.right} exceeds 360dp root ${rootBounds.right}", desktopBounds.right <= rootBounds.right + 1.dp)
    }

    @Test
    fun ociContainerCardKeepsSingleLineTitleAndFitsInside360dp() {
        val longName = "web-cache-redis-production-cluster-01"
        val ct = OciContainerConfig(
            id = 101,
            name = longName,
            imageRef = "registry.example.com/platform/redis-cluster:7.4-alpine",
            sizeGb = 4,
            ociUidBase = 200_008_000,
            ports = listOf(OciPortConfig(18080, 80, "tcp", false)),
        )
        val live = LiveInstanceStatus(
            id = 101,
            name = longName,
            state = "Running",
            laneAUid = 200_008_000,
            securityTier = "L2",
            leaderPid = 2222,
            taskCount = 4,
            memoryBytes = 64L * 1024 * 1024,
            isOci = true,
            ociHealthStatus = "healthy",
        )
        setNarrowContent {
            OciContainerCard(
                ct = ct,
                live = live,
                daemonConnected = true,
                busy = false,
                onStart = {},
                onRestart = {},
                onStop = {},
                onShell = {},
                onLogs = {},
                onDetails = {},
                onEdit = {},
                onTrim = {},
                onDelete = {},
                onOpenPort = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertSingleLineText("oci_card_title_101")

        val moreBounds = rule.onNodeWithTag("oci_card_more_101").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("OCI overflow right ${moreBounds.right} exceeds 360dp root ${rootBounds.right}", moreBounds.right <= rootBounds.right + 1.dp)

        val stopBounds = rule.onNodeWithTag("oci_card_stop_101").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("OCI Stop button right ${stopBounds.right} exceeds 360dp root ${rootBounds.right}", stopBounds.right <= rootBounds.right + 1.dp)
    }

    @Test
    fun containersTabPodGroupEmptyLinuxAndSettingsRenderCleanlyAt360dp() {
        val podCt = OciContainerConfig(
            id = 101,
            name = "web-cache-redis-production-cluster-01",
            imageRef = "redis:7-alpine",
            sizeGb = 2,
            ociUidBase = 200_008_000,
            podId = "pod_web",
            serviceName = "redis",
        )
        val state = AegisUiState(
            daemonConnected = true,
            ociPods = listOf(OciPodRecord("pod_web", "web-cache-stack", listOf(101))),
            livePods = mapOf("pod_web" to LivePodStatus("pod_web", "web-cache-stack", 999, listOf(101), listOf("redis"), true)),
            ociContainers = listOf(podCt),
        )
        setNarrowContent {
            ContainersTab(
                state = state,
                onOpenCompose = {},
                onOpenRegistries = {},
                onCancelComposeDeploy = {},
                onPullImage = {},
                onImportArchive = {},
                onCreateVolume = { _, _ -> },
                onStartPod = {},
                onStopPod = {},
                onDeletePod = {},
                onRunImage = {},
                onDeleteImage = {},
                onDeleteVolume = {},
                onStartContainer = {},
                onRestartContainer = {},
                onStopContainer = {},
                onOpenContainerDetail = {},
                onEditContainer = {},
                onTrimContainer = {},
                onViewLogs = {},
                onShell = {},
                onDeleteContainer = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        listOf("oci_seg_0", "oci_seg_1", "oci_seg_2").forEach { tag ->
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
        rule.onNodeWithText("Containers").assertIsDisplayed()
        rule.onNodeWithTag("pod_card_pod_web").assertIsDisplayed()
        rule.onNodeWithTag("oci_card_101").assertIsDisplayed()
    }

    @Test
    fun emptyLinuxTabAndSettingsTabRenderCleanlyAt360dp() {
        setNarrowContent {
            LinuxTab(
                state = AegisUiState(daemonConnected = true),
                onConnect = {},
                onRefresh = {},
                onDeployDistro = { _, _, _, _, _, _, _, _ -> },
                onImportTarball = { _, _, _, _, _ -> },
                onImportBackup = {},
                onStart = {},
                onStop = {},
                onDesktop = {},
                onTerminal = {},
                onOpenDetails = {},
                onSendSafFile = { _, _ -> },
                onToggleFreeze = { _, _ -> },
                onDelete = {},
            )
        }
        rule.onNodeWithTag("linux_empty_state").assertIsDisplayed()
        rule.onNodeWithText("Create First Linux Host").assertIsDisplayed()
    }

    @Test
    fun settingsTabRendersCleanlyAt360dp() {
        setNarrowContent {
            SettingsTab(
                state = AegisUiState(
                    daemonConnected = true,
                    driverProfiles = listOf("turnip_kgsl_25_1"),
                    bootCircuitTripped = true,
                ),
            )
        }
        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        rule.onNodeWithText("Appearance").assertIsDisplayed()
        rule.onNodeWithText("Workstation").assertIsDisplayed()
        rule.onNodeWithText("System & Advanced").performScrollTo().assertIsDisplayed()
        for (tag in listOf(
            "settings_row_desktop_display",
            "settings_row_input_terminal",
            "settings_row_power_boot",
            "settings_row_mirrors_network",
            "settings_row_graphics_drivers",
            "settings_row_diagnostics",
            "settings_uninstall_btn",
        )) {
            val b = rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag right ${b.right} exceeds 360dp root ${rootBounds.right}", b.right <= rootBounds.right + 1.dp)
        }
    }

    @Test
    fun lightModeRendersMainScaffoldLinuxCardOciCardAndSettingsCleanlyAt360dp() {
        val activeView = mutableStateOf(0)
        val linuxCfg = InstanceConfig(id = 1, name = "ubuntu-workstation-production-01", distro = "Ubuntu 24.04", sizeGb = 16, hasCheckpoint = true)
        val linuxLive = LiveInstanceStatus(
            id = 1, name = linuxCfg.name, state = "Running", laneAUid = 8001, securityTier = "L2",
            leaderPid = 1001, taskCount = 8, memoryBytes = 192L * 1024 * 1024, gpuModeActive = "track1_adreno_turnip",
        )
        val ociCfg = OciContainerConfig(
            id = 101, name = "postgres-primary-cluster-node-01", imageRef = "postgres:16-alpine",
            sizeGb = 4, ociUidBase = 200_008_000, ports = listOf(OciPortConfig(15432, 5432, "tcp", false)),
        )
        val ociLive = LiveInstanceStatus(
            id = 101, name = ociCfg.name, state = "Running", laneAUid = 200_008_000, securityTier = "L2",
            leaderPid = 2002, taskCount = 5, memoryBytes = 96L * 1024 * 1024, isOci = true, ociHealthStatus = "healthy",
        )
        var themeSwitches = 0

        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            AegisMainScaffold(
                selectedTab = activeView.value,
                daemonConnected = true,
                busy = false,
                onSelectTab = {},
                onConnect = {},
                onOpenHostOverview = {},
            ) {
                when (activeView.value) {
                    0 -> LinuxInstanceCard(
                        cfg = linuxCfg, live = linuxLive, daemonConnected = true, busy = false,
                        onStart = {}, onStop = {}, onDesktop = {}, onTerminal = {},
                        onOpenDetails = {}, onSendFile = {}, onToggleFreeze = {}, onDelete = {},
                    )
                    1 -> OciContainerCard(
                        ct = ociCfg, live = ociLive, daemonConnected = true, busy = false,
                        onStart = {}, onRestart = {}, onStop = {}, onShell = {}, onLogs = {},
                        onDetails = {}, onEdit = {}, onTrim = {}, onDelete = {}, onOpenPort = {},
                    )
                    else -> SettingsTab(
                        state = AegisUiState(daemonConnected = true, themeMode = AegisThemeMode.LIGHT),
                        onSetThemeMode = { themeSwitches++ },
                    )
                }
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertSingleLineText("linux_card_title_1")
        assertTrue(rule.onNodeWithTag("linux_card_more_1").assertIsDisplayed().getUnclippedBoundsInRoot().right <= rootBounds.right + 1.dp)

        rule.runOnIdle { activeView.value = 1 }
        rule.waitForIdle()
        assertSingleLineText("oci_card_title_101")
        assertTrue(rule.onNodeWithTag("oci_card_more_101").assertIsDisplayed().getUnclippedBoundsInRoot().right <= rootBounds.right + 1.dp)

        rule.runOnIdle { activeView.value = 3 }
        rule.waitForIdle()
        rule.onNodeWithText("Appearance").assertIsDisplayed()
        rule.onNodeWithText("Workstation").assertIsDisplayed()
        rule.onNodeWithTag("settings_theme_dark").assertIsDisplayed().performClick()
        assertEquals(1, themeSwitches)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h480dp-xxhdpi")
    fun landscape800x480UsesNavigationRailAndShowsDeterminateCancelableProgress() {
        var cancelClicks = 0
        rule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(800.dp, 480.dp)),
            ) {
                AegisBoxTheme {
                    val snackbar = remember { SnackbarHostState() }
                    AegisMainScaffold(
                        selectedTab = 2,
                        daemonConnected = true,
                        busy = true,
                        busyProgress = 0.42f,
                        busyLabel = UiText.Dynamic("Downloading Ubuntu 24.04: 42%"),
                        canCancelBusy = true,
                        snackbarHostState = snackbar,
                        onSelectTab = {},
                        onConnect = {},
                        onOpenHostOverview = {},
                        onCancelBusy = { cancelClicks++ },
                    ) {}
                }
            }
        }

        rule.onNodeWithTag("aegis_nav_rail").assertIsDisplayed()
        rule.onNodeWithTag("aegis_bottom_nav").assertDoesNotExist()
        listOf("nav_tab_0", "nav_tab_1", "nav_tab_2", "nav_tab_3").forEach { tag ->
            rule.onNodeWithTag(tag).assertIsDisplayed()
        }
        rule.onNodeWithTag("busy_progress_strip").assertIsDisplayed()
        rule.onNodeWithText("42%").assertIsDisplayed()
        rule.onNodeWithTag("busy_cancel_btn").assertIsDisplayed().performClick()
        assertEquals(1, cancelClicks)
    }

    @Test
    fun togglingHideChromeOnAegisMainScaffoldPreservesRememberedContentState() {
        val hideChrome = mutableStateOf(false)
        val observedTokens = mutableListOf<Any>()
        var disposeCount = 0

        rule.setContent {
            AegisBoxTheme {
                AegisMainScaffold(
                    selectedTab = 2,
                    daemonConnected = true,
                    busy = true,
                    busyLabel = UiText.Dynamic("Connecting display..."),
                    snackbarHostState = null,
                    onSelectTab = {},
                    onConnect = {},
                    onOpenHostOverview = {},
                    hideChrome = hideChrome.value,
                ) {
                    val stableToken = remember { Any() }
                    observedTokens.add(stableToken)
                    DisposableEffect(Unit) {
                        onDispose { disposeCount++ }
                    }
                    Text(
                        text = if (hideChrome.value) "fullscreen-slot" else "windowed-slot",
                        modifier = Modifier.testTag("stable_desktop_slot"),
                    )
                }
            }
        }

        rule.onNodeWithTag("stable_desktop_slot").assertIsDisplayed()
        rule.onNodeWithTag("aegis_bottom_nav").assertIsDisplayed()
        rule.onNodeWithTag("busy_progress_strip").assertIsDisplayed()
        val initialToken = observedTokens.first()

        // Enter fullscreen (hideChrome = true): chrome hides, content slot is NOT disposed
        rule.runOnIdle { hideChrome.value = true }
        rule.waitForIdle()
        rule.onNodeWithTag("stable_desktop_slot").assertIsDisplayed()
        rule.onNodeWithTag("aegis_bottom_nav").assertDoesNotExist()
        rule.onNodeWithTag("busy_progress_strip").assertDoesNotExist()
        assertEquals("Entering fullscreen must not dispose content slot", 0, disposeCount)
        assertTrue("Remembered state token must stay identical", observedTokens.all { it === initialToken })

        // Exit fullscreen (hideChrome = false): chrome restores, content slot STILL not disposed
        rule.runOnIdle { hideChrome.value = false }
        rule.waitForIdle()
        rule.onNodeWithTag("stable_desktop_slot").assertIsDisplayed()
        rule.onNodeWithTag("aegis_bottom_nav").assertIsDisplayed()
        assertEquals("Exiting fullscreen must not dispose content slot", 0, disposeCount)
        assertTrue("Remembered state token must stay identical after cycle", observedTokens.all { it === initialToken })
    }

    @Test
    fun desktopPreWarmCardAndDefaultHiddenFpsPillBehaveDeterministically() {
        val stateHolder = mutableStateOf(
            DesktopUiState(
                desktopInstanceId = 1,
                desktopBootPhase = DesktopBootPhase.INSTALLING_DESKTOP,
                desktopConnected = true,
                desktopFps = 60,
                desktopWidth = 1280,
                desktopHeight = 720,
            ),
        )
        var retryClicks = 0

        setNarrowContent {
            val ds = stateHolder.value
            val showPreWarm = ds.desktopBootPhase != DesktopBootPhase.IDLE && ds.desktopBootPhase != DesktopBootPhase.READY
            Box(Modifier.fillMaxSize()) {
                DesktopPreWarmOverlay(visible = showPreWarm, desktop = ds, onRetry = { retryClicks++ })
                DesktopFpsOverlayPill(desktop = ds)
            }
        }

        // FPS pill defaults OFF; Pre-Warm card shows installing headline + 15-30s hint
        rule.onNodeWithTag("desktop_fps_pill").assertDoesNotExist()
        rule.onNodeWithTag("desktop_prewarm_card").assertIsDisplayed()
        rule.onNodeWithText("Preparing desktop components…").assertIsDisplayed()
        rule.onNodeWithText("First-time setup takes about 15–30 seconds. Future launches will be instant.").assertIsDisplayed()

        // Transition to FAILED -> Retry button appears and invokes callback
        rule.runOnIdle {
            stateHolder.value = stateHolder.value.copy(
                desktopBootPhase = DesktopBootPhase.FAILED,
                desktopBootError = UiText.Dynamic("X11 socket timeout"),
            )
        }
        rule.waitForIdle()
        rule.onNodeWithText("Unable to start desktop").assertIsDisplayed()
        rule.onNodeWithText("X11 socket timeout").assertIsDisplayed()
        rule.onNodeWithTag("desktop_boot_retry_btn").assertIsDisplayed().performClick()
        assertEquals(1, retryClicks)

        // Transition to READY + toggle FPS ON -> Pre-Warm card disappears, FPS pill renders
        rule.runOnIdle {
            stateHolder.value = stateHolder.value.copy(
                desktopBootPhase = DesktopBootPhase.READY,
                desktopBootError = null,
                showFpsOverlay = true,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("desktop_prewarm_card").assertDoesNotExist()
        rule.onNodeWithTag("desktop_fps_pill").assertIsDisplayed()
        rule.onNodeWithText("60 fps · 1280×720").assertIsDisplayed()
    }

    @Test
    fun systemDiagnosticsLongKernelNeverWrapsLabelOrOverlapsAt360dp130Percent() {
        val longKernel = "6.6.66-android15-8-gd0c43a640eab-ab13894512-4k"
        val probe = JSONObject()
            .put("selinux_enforcing", true)
            .put("page_size", 16384L)
            .put("security_tier", "L3")
            .put("kernel_release", longKernel)
            .put("has_netns_tproxy", true)
            .put("has_netns_tproxy_v6", true)
            .put("has_uts_ns", true)
            .put("has_pid_ns", false)
            .put("has_resize2fs", true)
            .put("data_total_bytes", 128L * 1024 * 1024 * 1024)
        setNarrowContent {
            SystemDiagnosticsScreen(
                state = AegisUiState(
                    daemonConnected = true,
                    netRelayActive = true,
                    probeJson = probe,
                ),
                onBack = {},
                onRunSelfTest = {},
                onLaunch3dGpuDemo = {},
                onTestAudioBridge = {},
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        assertSingleLineText("diag_cap_kernel_label")
        val labelBounds = rule.onNodeWithTag("diag_cap_kernel_label").assertIsDisplayed().getUnclippedBoundsInRoot()
        val valueBounds = rule.onNodeWithTag("diag_cap_kernel_value").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Kernel label bottom ${labelBounds.bottom} must sit above value top ${valueBounds.top} (no overlap)",
            labelBounds.bottom <= valueBounds.top + 1.dp,
        )
        assertTrue(
            "Kernel value right ${valueBounds.right} must stay inside 360dp viewport ${rootBounds.right}",
            valueBounds.right <= rootBounds.right + 1.dp,
        )
        rule.onNodeWithTag("diag_tier_header")
            .assertIsDisplayed()
            .assertTextContains("Enforcing", substring = true)

        for ((lblTag, valTag) in listOf(
            "diag_cap_tunnel_label" to "diag_cap_tunnel_value",
            "diag_cap_storage_guard_label" to "diag_cap_storage_guard_value",
        )) {
            val lbl = rule.onNodeWithTag(lblTag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            val v = rule.onNodeWithTag(valTag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$lblTag must sit above $valTag (no overlap)", lbl.bottom <= v.top + 1.dp)
            assertTrue("$valTag right ${v.right} exceeds 360dp root ${rootBounds.right}", v.right <= rootBounds.right + 1.dp)
        }
    }

    @Test
    fun busyProgressStripWrapsLongDownloadLabelToTwoLinesAt360dp130Percent() {
        setNarrowContent {
            AegisMainScaffold(
                selectedTab = 0,
                daemonConnected = true,
                busy = true,
                busyProgress = 0.64f,
                busyLabel = UiText.Dynamic("Downloading Ubuntu 24.04 (18.2 / 28.4 MB)"),
                canCancelBusy = true,
                onSelectTab = {},
                onConnect = {},
                onOpenHostOverview = {},
                onCancelBusy = {},
            ) {}
        }

        val node = rule.onNodeWithTag("busy_progress_label").assertIsDisplayed().fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val ok = node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for busy_progress_label", ok && layouts.isNotEmpty())
        val layout = layouts.first()
        assertTrue("Progress label should wrap cleanly within 2 lines (got ${layout.lineCount})", layout.lineCount in 1..2)
        assertFalse("Progress label must not ellipsize MB counter on 2 lines", layout.isLineEllipsized(layout.lineCount - 1))
    }

    @Test
    fun frozenLinuxCardShowsPausedBadgeAndPrimaryResumeActionAt360dp() {
        var resumeCalls = 0
        val cfg = InstanceConfig(id = 1, name = "ubuntu-workstation", distro = "SAF Custom Rootfs", sizeGb = 16)
        val live = LiveInstanceStatus(
            id = 1,
            name = cfg.name,
            state = "frozen",
            laneAUid = 8001,
            securityTier = "L2",
            leaderPid = 4321,
            taskCount = 1,
            memoryBytes = 128L * 1024 * 1024,
            gpuModeActive = "track2_virgl_venus",
        )
        setNarrowContent {
            LinuxInstanceCard(
                cfg = cfg,
                live = live,
                daemonConnected = true,
                busy = false,
                onStart = {},
                onStop = {},
                onDesktop = {},
                onTerminal = {},
                onOpenDetails = {},
                onSendFile = {},
                onToggleFreeze = { wasFrozen -> if (wasFrozen) resumeCalls++ },
                onDelete = {},
            )
        }

        rule.onNodeWithTag("linux_card_paused_badge_1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Paused", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Custom Imported Linux", substring = true, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("1 task", substring = true, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("linux_card_resume_1").assertIsDisplayed().performClick()
        assertEquals(1, resumeCalls)
        rule.onNodeWithTag("linux_card_stop_1").assertIsDisplayed()
    }

    @Test
    fun hostOverviewSheetDisplaysUnclippedDiagnosticsAndStaysOpenOnRefresh() {
        var refreshed = 0
        var dismissed = 0
        setNarrowContent {
            HostOverviewSheet(
                state = AegisUiState(daemonConnected = true, dnsPort = 5353, vpnProxyMode = "auto", vpnProxyPort = 18088),
                onDismiss = { dismissed++ },
                onRefresh = { refreshed++ },
                onOpenDiagnostics = {},
            )
        }

        val diagNode = rule.onNodeWithTag("host_overview_diag_label", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        val ok = diagNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true
        assertTrue("Expected TextLayoutResult for Diagnostics button label", ok && layouts.isNotEmpty())
        val layout = layouts.first()
        assertEquals(1, layout.lineCount)
        assertFalse("Diagnostics label must not ellipsize at 360dp / 1.3x", layout.isLineEllipsized(0))
        assertEquals(
            "All characters of Diagnostics must be visible without clipping",
            layout.layoutInput.text.length,
            layout.getLineEnd(0, visibleEnd = true),
        )

        rule.onNodeWithTag("host_overview_refresh_btn").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, refreshed)
        assertEquals("Refresh must keep HostOverviewSheet open", 0, dismissed)
        rule.onNodeWithTag("host_overview_refreshed_notice").assertIsDisplayed()
    }

    @Test
    fun instanceDetailSshRowAndSettingsUpdateButtonFitInside360dpAt130Percent() {
        val activeView = mutableStateOf(0)
        val cfg = InstanceConfig(
            id = 1,
            name = "ubuntu-dev",
            distro = "Ubuntu 24.04",
            sizeGb = 16,
            ssh = InstanceSshConfig(enabled = true, port = 2201, bindLan = false),
        )
        setNarrowContent {
            if (activeView.value == 0) {
                InstanceDetailScreen(
                    cfg = cfg,
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {}, onSetDriverProfile = {}, onSetSudoPolicy = {}, onCopySudoToken = {},
                    onSetPowerProfile = {}, onToggleAutoStart = {}, onToggleOciCtl = {},
                    onCreateCheckpoint = {}, onRollbackCheckpoint = {}, onCommitCheckpoint = {},
                    onSendSafFile = {}, onTrim = {}, onExportBackup = {}, onDelete = {},
                    sshState = InstanceSshLiveState(installed = true, running = true, activePort = 2201, activeBind = "127.0.0.1"),
                )
            } else {
                SettingsTab(state = AegisUiState(daemonConnected = true))
            }
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val sshBounds = rule.onNodeWithTag("detail_ssh_row").performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("detail_ssh_row right ${sshBounds.right} exceeds 360dp root ${rootBounds.right}", sshBounds.right <= rootBounds.right + 1.dp)
        val clipToggleBounds = rule.onNodeWithTag("detail_clipboard_sync_toggle").performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("detail_clipboard_sync_toggle right ${clipToggleBounds.right} exceeds 360dp root ${rootBounds.right}", clipToggleBounds.right <= rootBounds.right + 1.dp)

        rule.runOnIdle { activeView.value = 1 }
        rule.waitForIdle()
        val updateBounds = rule.onNodeWithTag("settings_check_updates_btn").performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("settings_check_updates_btn right ${updateBounds.right} exceeds 360dp root ${rootBounds.right}", updateBounds.right <= rootBounds.right + 1.dp)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h640dp-xxhdpi")
    fun settingsAboutHeaderPlacesVersionBesideTitleAndGivesSubtitleFullWidthAt130PercentZhCn() {
        setNarrowContent {
            io.github.beingnoability.aegisbox.ui.settings.SettingsAboutSection(
                updateState = AppUpdateUiState.Idle,
                onCheckForUpdates = {},
                onOpenReleasePage = {},
                versionName = "1.3.0-debug",
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        val titleBounds = rule.onNodeWithTag("settings_about_title").assertIsDisplayed().getUnclippedBoundsInRoot()
        val versionBounds = rule.onNodeWithTag("settings_about_version").assertIsDisplayed().getUnclippedBoundsInRoot()
        val subtitleBounds = rule.onNodeWithTag("settings_about_subtitle").assertIsDisplayed().getUnclippedBoundsInRoot()

        assertTrue("Version must sit to the right of title on the header row", versionBounds.left >= titleBounds.right - 1.dp)
        assertTrue("Version right ${versionBounds.right} must fit inside 360dp viewport", versionBounds.right <= rootBounds.right + 1.dp)
        assertTrue("Subtitle top ${subtitleBounds.top} must sit below header row bottom ${titleBounds.bottom}", subtitleBounds.top >= titleBounds.bottom - 1.dp)
        assertTrue(
            "Subtitle right ${subtitleBounds.right} must span full card width to version right ${versionBounds.right} (past title right ${titleBounds.right})",
            subtitleBounds.right >= versionBounds.right - 1.dp &&
                subtitleBounds.right > titleBounds.right + 11.dp &&
                subtitleBounds.right <= rootBounds.right + 1.dp,
        )
        assertSingleLineText("settings_about_version")
    }
}
