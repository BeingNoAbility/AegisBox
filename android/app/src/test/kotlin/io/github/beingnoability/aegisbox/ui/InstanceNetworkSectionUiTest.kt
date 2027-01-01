package io.github.beingnoability.aegisbox.ui

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.core.BackupManifestDto
import io.github.beingnoability.aegisbox.core.DaemonExecResult
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DistroSshProfiles
import io.github.beingnoability.aegisbox.core.ExchangeExportResult
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.MirroredPortEntry
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.SshKeyTools
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultManager
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.linux.InstanceNetworkSection
import io.github.beingnoability.aegisbox.ui.settings.SystemDiagnosticsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
class InstanceNetworkSectionUiTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmpDir = TemporaryFolder()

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

    private fun sampleCfg(networkMode: String = "transparent") = InstanceConfig(
        id = 1,
        name = "ubuntu-dev",
        distro = "Ubuntu 24.04",
        sizeGb = 16,
        networkMode = networkMode,
    )

    private fun runningLive(
        transparentNetActive: Boolean = true,
        desktopNetworkMode: String = "transparent",
        mirroredPorts: List<MirroredPortEntry> = emptyList(),
    ) = LiveInstanceStatus(
        id = 1,
        name = "ubuntu-dev",
        state = "Running",
        laneAUid = 8001,
        securityTier = "L2",
        leaderPid = 1234,
        taskCount = 5,
        memoryBytes = 128L * 1024 * 1024,
        transparentNetActive = transparentNetActive,
        desktopNetworkMode = desktopNetworkMode,
        mirroredPorts = mirroredPorts,
    )

    @Test
    fun transparentRunningWithIpv6AndMirroredPortsCopiesUrlAndShowsConflictBadge() {
        var selectedMode: String? = null
        val messages = mutableListOf<String>()

        setNarrowContent(themeMode = AegisThemeMode.DARK) {
            InstanceNetworkSection(
                cfg = sampleCfg("transparent"),
                live = runningLive(
                    transparentNetActive = true,
                    desktopNetworkMode = "transparent",
                    mirroredPorts = listOf(
                        MirroredPortEntry(port = 3000, conflict = false),
                        MirroredPortEntry(port = 8080, conflict = true),
                    ),
                ),
                hostHasIpv6 = true,
                busy = false,
                onSelectNetworkMode = { selectedMode = it },
                onShowMessage = { messages.add(it) },
            )
        }

        val rootBounds = rule.onNodeWithTag("narrow_viewport").getUnclippedBoundsInRoot()
        rule.onNodeWithTag("detail_network_live_badge")
            .assertIsDisplayed()
            .assertTextContains("Transparent · IPv4 + IPv6", substring = true)
        rule.onNodeWithTag("detail_network_restart_hint").assertDoesNotExist()
        rule.onNodeWithTag("detail_network_mirrored_ports").assertIsDisplayed()

        // Verify narrow-screen bounds and tap-to-copy clipboard behavior
        val port3000 = rule.onNodeWithTag("detail_mirrored_port_3000").assertIsDisplayed()
        assertTrue(port3000.getUnclippedBoundsInRoot().right <= rootBounds.right + 1.dp)
        port3000.performClick()

        val cm = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        assertNotNull(clip)
        assertEquals("http://127.0.0.1:3000", clip!!.getItemAt(0).text.toString())
        assertEquals(listOf("Copied http://127.0.0.1:3000"), messages)

        // Conflict port renders warning icon and tapping it shows conflict notice without overwriting clipboard
        rule.onNodeWithTag("detail_mirrored_port_8080").assertIsDisplayed().performClick()
        rule.onNodeWithTag("detail_mirrored_port_conflict_8080", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("http://127.0.0.1:3000", cm.primaryClip!!.getItemAt(0).text.toString())
        assertEquals(2, messages.size)
        assertTrue(messages.last().contains("already in use", ignoreCase = true))

        // Switching to Shared Android network invokes callback
        rule.onNodeWithTag("detail_network_mode_host_shared").assertIsDisplayed().performClick()
        assertEquals("host_shared", selectedMode)
    }

    @Test
    fun transparentIpv4OnlyAndPendingRestartNoteRenderCorrectly() {
        setNarrowContent(themeMode = AegisThemeMode.LIGHT) {
            InstanceNetworkSection(
                cfg = sampleCfg("host_shared"),
                live = runningLive(
                    transparentNetActive = true,
                    desktopNetworkMode = "transparent",
                ),
                hostHasIpv6 = false,
                busy = false,
                onSelectNetworkMode = {},
            )
        }

        rule.onNodeWithTag("detail_network_live_badge")
            .assertIsDisplayed()
            .assertTextContains("Transparent · IPv4", substring = true)
        rule.onNodeWithTag("detail_network_restart_hint").assertIsDisplayed()
        rule.onNodeWithTag("detail_network_mirrored_ports").assertDoesNotExist()
    }

    @Test
    fun sharedNetworkModeBadgeDisplaysWhenTransparentInactive() {
        setNarrowContent {
            InstanceNetworkSection(
                cfg = sampleCfg("host_shared"),
                live = runningLive(
                    transparentNetActive = false,
                    desktopNetworkMode = "host_shared",
                ),
                hostHasIpv6 = true,
                busy = false,
                onSelectNetworkMode = {},
            )
        }

        rule.onNodeWithTag("detail_network_live_badge")
            .assertIsDisplayed()
            .assertTextContains("Shared Android network", substring = true)
        rule.onNodeWithTag("detail_network_restart_hint").assertDoesNotExist()
    }

    @Test
    fun systemDiagnosticsDisplaysTproxyIpv4Ipv6AndFallbackStates() {
        val probeV6 = JSONObject()
            .put("selinux_enforcing", true)
            .put("page_size", 4096L)
            .put("security_tier", "L2")
            .put("kernel_release", "6.6.66-android15-8")
            .put("has_netns_tproxy", true)
            .put("has_netns_tproxy_v6", true)
            .put("has_uts_ns", true)
            .put("has_pid_ns", false)
            .put("has_resize2fs", true)
        setNarrowContent {
            SystemDiagnosticsScreen(
                state = AegisUiState(
                    daemonConnected = true,
                    netRelayActive = true,
                    hostHasIpv6 = true,
                    probeJson = probeV6,
                ),
                onBack = {},
                onRunSelfTest = {},
                onLaunch3dGpuDemo = {},
                onTestAudioBridge = {},
            )
        }

        rule.onNodeWithTag("diag_cap_tunnel_value")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("Transparent TPROXY (IPv4 + IPv6)", substring = true)
        rule.onNodeWithText("Upstream IPv6").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Socket FD Broker").performScrollTo().assertIsDisplayed()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun sshControllerLivePublishesAndClearsPortsInTransparentModeOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vault = VaultManager(tmpDir.newFolder("f_ssh"), tmpDir.newFolder("c_ssh"))
        val key = SshKeyTools.generateEcdsaP256KeyPair("net").publicKeyLine
        val inst = vault.allocateSparseInstance("dev", "Alpine 3.21", 4)
        val publishedHistory = mutableListOf<Pair<Int, List<OciPortConfig>>>()
        val executedScripts = mutableListOf<String>()

        val fakeDaemon = object : DaemonGateway {
            override val isConnected: Boolean = true
            override fun updatePublishedPorts(id: Int, ports: List<OciPortConfig>) {
                publishedHistory.add(id to ports)
            }
            override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult {
                val script = argv.lastOrNull().orEmpty()
                executedScripts.add(script)
                return when {
                    script.contains("installed=\$installed") -> DaemonExecResult(0, "installed=1\nrunning=0\npid=\npm=apk\n", "")
                    script.contains(DistroSshProfiles.MARKER_KEYS_SYNCED) -> DaemonExecResult(0, "${DistroSshProfiles.MARKER_KEYS_SYNCED}\n", "")
                    script.contains(DistroSshProfiles.MARKER_STARTED) -> DaemonExecResult(0, "${DistroSshProfiles.MARKER_STARTED} pid=9001 bind=127.0.0.1 port=2233\n", "")
                    script.contains(DistroSshProfiles.MARKER_STOPPED) -> DaemonExecResult(0, "${DistroSshProfiles.MARKER_STOPPED}\n", "")
                    else -> DaemonExecResult(0, "", "")
                }
            }
            override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
            override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
            override fun probeRawJson(): String = "{}"
            override fun listInstances(): List<LiveInstanceStatus> = emptyList()
            override fun updateNetRelay(sockPath: String?, token: String?) {}
            override fun createPod(podId: String, name: String, dnsPort: Int, proxyUrl: String?, netRelaySockPath: String?, netRelayToken: String?): LivePodStatus = throw UnsupportedOperationException()
            override fun stopPod(podId: String) {}
            override fun listPods(): List<LivePodStatus> = emptyList()
            override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {}
            override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
            override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
            override fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto = StorageOpResultDto()
            override fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto = StorageOpResultDto()
            override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
            override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
            override fun formatVolume(volumeName: String, volumeImagePath: String) {}
            override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?, timezone: String?, tzPosix: String?) {}
            override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?, timezone: String?, tzPosix: String?, netRelaySockPath: String?, netRelayToken: String?, publishedPorts: List<OciPortConfig>) {}
            override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
            override fun setPowerProfile(id: Int, profile: String) {}
            override fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
            override fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
            override fun createCheckpoint(deltaPath: String, label: String) {}
            override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
            override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String = ""
            override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> = emptyList()
            override fun exportExchangeFileToStream(id: Int, guestFilename: String, out: OutputStream, onProgress: (Long) -> Unit): ExchangeExportResult = ExchangeExportResult(guestFilename, 0L)
            override fun launchPresenter(id: Int, displaySockPath: String, width: Int, height: Int, token: String, testPattern: Boolean, refreshHz: Int, dpi: Int): String = ""
            override fun stopPresenter(id: Int) {}
            override fun stopInstance(id: Int) {}
            override fun freezeInstance(id: Int) {}
            override fun thawInstance(id: Int) {}
            override fun trimInstance(id: Int): StorageOpResultDto = StorageOpResultDto()
            override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle = throw UnsupportedOperationException()
            override fun refreshXlorieXkb(id: Int): Boolean = false
            override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
            override fun shutdownDaemon() {}
            override fun closeLocalServer() {}
        }

        val controller = InstanceSshController(
            scope = this,
            daemon = fakeDaemon,
            vault = vault,
            activeMaintenanceIds = mutableSetOf(),
            liveStatusesProvider = {
                mapOf(inst.id to runningLive(transparentNetActive = true, desktopNetworkMode = "transparent"))
            },
            ioDispatcher = dispatcher,
        )

        // Start SSH with bindLan = true in Transparent mode -> Dropbear binds 127.0.0.1 inside NetNS,
        // and daemon receives live updatePublishedPorts(inst.id, [2233:2233 tcp bindLan=true])!
        controller.saveAndApplySsh(
            inst,
            InstanceSshConfig(enabled = true, port = 2233, bindLan = true, authorizedKeys = listOf(key)),
            isRunning = true,
            isFrozen = false,
        )
        advanceUntilIdle()
        assertTrue(executedScripts.any { it.contains("BIND='127.0.0.1'") && it.contains("PORT='2233'") })
        assertEquals(
            listOf(inst.id to listOf(OciPortConfig(2233, 2233, "tcp", true))),
            publishedHistory,
        )

        // Stop SSH in Transparent mode -> live updatePublishedPorts(inst.id, emptyList())
        controller.stopInstanceSsh(inst, isRunning = true)
        advanceUntilIdle()
        assertEquals(inst.id to emptyList<OciPortConfig>(), publishedHistory.last())
    }
}
