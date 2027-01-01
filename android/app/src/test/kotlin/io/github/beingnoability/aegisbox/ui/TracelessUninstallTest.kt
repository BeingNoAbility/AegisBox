package io.github.beingnoability.aegisbox.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.BackupManifestDto
import io.github.beingnoability.aegisbox.core.DaemonExecResult
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DaemonShutdownOutcome
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.ExchangeExportResult
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultManager
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.core.VaultWipeResult
import io.github.beingnoability.aegisbox.ui.settings.handleUninstallActivityResult
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.xml.parsers.DocumentBuilderFactory

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TracelessUninstallTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun manifestDeclaresRequestDeletePackagesAndForbidsStoragePerms() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("android/app/src/main/AndroidManifest.xml"),
        )
        val manifest = candidates.firstOrNull { it.exists() }
        assertNotNull("Could not locate AndroidManifest.xml", manifest)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifest!!)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val perms = mutableSetOf<String>()
        val nodes = doc.getElementsByTagName("uses-permission")
        for (i in 0 until nodes.length) {
            val name = nodes.item(i).attributes?.getNamedItemNS(androidNs, "name")?.nodeValue
            if (!name.isNullOrBlank()) perms.add(name)
        }
        assertTrue(
            "AndroidManifest.xml must declare REQUEST_DELETE_PACKAGES for ACTION_DELETE on API 28+",
            "android.permission.REQUEST_DELETE_PACKAGES" in perms,
        )
        val forbidden = listOf(
            "MANAGE_EXTERNAL_STORAGE",
            "READ_MEDIA_",
            "READ_EXTERNAL_STORAGE",
            "WRITE_EXTERNAL_STORAGE",
        )
        assertTrue(
            "Manifest must never request broad storage permissions",
            perms.none { p -> forbidden.any { p.contains(it) } },
        )
    }

    @Test
    fun wipeAllVaultDataRemovesEntriesRecreatesSkeletonAndDoesNotFollowSymlinks() {
        val filesDir = tmp.newFolder("files")
        val cacheDir = tmp.newFolder("cache")
        val externalVictimDir = tmp.newFolder("victim")
        val victimFile = File(externalVictimDir, "keep.txt").apply { writeText("must survive") }

        val paths = VaultPaths(filesDir, cacheDir)
        File(paths.instancesRoot, "inst_1").apply { mkdirs() }.let { dir ->
            File(dir, "rootfs.img").writeText("dummy")
        }
        File(paths.volumesRoot, "data.img").writeText("vol")
        File(paths.runRoot, "ct_1").apply { mkdirs() }.let { dir ->
            File(dir, "oci.log").writeText("log")
        }
        paths.manifestFile.writeText("[]")

        // Symlink inside vault pointing outside — must unlink symlink without deleting victimFile
        val linkFile = File(paths.cacheRoot, "ext_link")
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(linkFile.toPath(), externalVictimDir.toPath())
            true
        }.getOrDefault(false)

        val result = paths.wipeAllVaultData()

        assertTrue("All vault entries should delete cleanly", result.allDeleted)
        assertTrue(result.remainingPaths.isEmpty())
        assertFalse(paths.manifestFile.exists())
        assertTrue(paths.instancesRoot.isDirectory && paths.instancesRoot.listFiles().isNullOrEmpty())
        assertTrue(paths.volumesRoot.isDirectory && paths.volumesRoot.listFiles().isNullOrEmpty())
        assertTrue(paths.runRoot.isDirectory && paths.runRoot.listFiles().isNullOrEmpty())
        if (symlinkCreated) {
            assertFalse(Files.exists(linkFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        }
        assertTrue("External symlink target must stay untouched", victimFile.exists())
    }

    @Test
    fun prepareTracelessUninstallStopsDaemonWipesDiskAndClearsAllInMemoryUiState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vault = VaultManager(tmp.newFolder("files_ok"), tmp.newFolder("cache_ok"))
        val created = vault.allocateSparseInstance(name = "ubuntu-dev", distro = "Ubuntu 24.04", sizeGb = 8)
        assertEquals(1, vault.listConfigs().size)

        val events = mutableListOf<String>()
        val secrets = RecordingSecretVault(events)
        val daemon = RecordingUninstallDaemon(DaemonShutdownOutcome.STOPPED_BY_RPC, events)
        val wipeEpoch = AtomicLong(0L)
        val stateFlow = MutableStateFlow(
            AegisUiState(
                selectedTab = 3,
                workspaceMode = 1,
                daemonConnected = true,
                themeMode = AegisThemeMode.DARK,
                appLanguageMode = AppLanguageMode.SIMPLIFIED_CHINESE,
                dnsPort = 5353,
                vpnProxyPort = 18080,
                netRelayActive = true,
                probeJson = JSONObject().put("has_netns_tproxy", true),
                configs = listOf(created),
                driverProfiles = listOf("turnip_v25"),
                liveStatuses = mapOf(
                    created.id to LiveInstanceStatus(
                        id = created.id,
                        name = created.name,
                        state = "Running",
                        laneAUid = 8001,
                        securityTier = "L1",
                        leaderPid = 1234,
                        taskCount = 3,
                        memoryBytes = 32_000_000L,
                    ),
                ),
                ociImages = listOf(
                    OciImageRecord(
                        id = "sha256:1",
                        reference = "nginx:alpine",
                        arch = "arm64",
                        configDigest = "sha256:cfg",
                        layerDigests = listOf("sha256:l1"),
                        entrypoint = emptyList(),
                        cmd = listOf("nginx"),
                        env = emptyList(),
                        workingDir = "/",
                        user = "",
                        exposedPorts = listOf(80),
                        totalBytes = 1024L,
                    ),
                ),
                ociVolumes = listOf(OciVolumeConfig(name = "pgdata", sizeGb = 1, imagePath = "/tmp/pgdata.img")),
                ociContainers = listOf(
                    OciContainerConfig(
                        id = 100,
                        name = "web",
                        imageRef = "nginx:alpine",
                        sizeGb = 4,
                        ociUidBase = 200_008_000,
                    ),
                ),
                ociPods = listOf(OciPodRecord(podId = "pod1", name = "stack", memberIds = listOf(100))),
                livePods = mapOf(
                    "pod1" to LivePodStatus(
                        podId = "pod1",
                        name = "stack",
                        holderPid = 4321,
                        memberIds = listOf(100),
                        serviceHosts = listOf("web"),
                    ),
                ),
                ociMirrors = listOf("https://mirror.example"),
                ociRegistryCreds = listOf(RegistryCredSummary("ghcr.io:443", "user")),
                exchangeFilesByInstance = mapOf(created.id to listOf(ExchangeFileEntry("a.txt", 12L, 0L))),
                activePtyInstanceId = created.id,
                selfTestLog = "self-check output",
                ociLogContainerId = 100,
                ociLogText = "nginx started",
            ),
        )

        var delivered: TracelessUninstallPayload? = null
        val coordinator = TracelessUninstallCoordinator(
            packageName = "io.github.beingnoability.aegisbox.github",
            scope = this,
            stateFlow = stateFlow,
            wipeEpoch = wipeEpoch,
            daemon = daemon,
            vault = vault,
            secretVault = secrets,
            onCancelActiveOperations = { events.add("cancel_ops") },
            onStopLocalRuntime = { events.add("stop_runtime") },
            onWipeControlToken = { events.add("wipe_ctrl_token") },
            onResetSubControllers = { events.add("reset_subcontrollers") },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        coordinator.prepareTracelessUninstall { payload -> delivered = payload }
        advanceUntilIdle()

        val payload = delivered
        assertNotNull("onReady must be called", payload)
        assertEquals(1L, wipeEpoch.get())
        assertTrue(payload!!.wipeResult.allDeleted)
        assertEquals(DaemonShutdownOutcome.STOPPED_BY_RPC, payload.daemonOutcome)

        // Ordering: cancel -> shutdown daemon -> stop runtime -> wipe secret key -> wipe ctrl token -> reset subcontrollers
        assertEquals(
            listOf("cancel_ops", "shutdown_daemon", "stop_runtime", "wipe_secret_key", "wipe_ctrl_token", "reset_subcontrollers"),
            events,
        )
        // Disk is truly wiped
        assertTrue(vault.listConfigs().isEmpty())

        // In-memory UI state has ZERO ghost Linux hosts, OCI containers, or stale statuses
        val st = stateFlow.value
        assertFalse(st.busy)
        assertFalse(st.daemonConnected)
        assertFalse(st.netRelayActive)
        assertEquals(0, st.dnsPort)
        assertEquals(0, st.vpnProxyPort)
        assertTrue(st.configs.isEmpty())
        assertTrue(st.liveStatuses.isEmpty())
        assertTrue(st.livePods.isEmpty())
        assertTrue(st.ociImages.isEmpty())
        assertTrue(st.ociVolumes.isEmpty())
        assertTrue(st.ociContainers.isEmpty())
        assertTrue(st.ociPods.isEmpty())
        assertTrue(st.ociMirrors.isEmpty())
        assertTrue(st.ociRegistryCreds.isEmpty())
        assertTrue(st.driverProfiles.isEmpty())
        assertTrue(st.exchangeFilesByInstance.isEmpty())
        assertNull(st.probeJson)
        assertNull(st.activePtyInstanceId)
        assertNull(st.ociLogContainerId)
        assertEquals("", st.ociLogText)
        assertEquals("", st.selfTestLog)
        // Preserves UI appearance/language preferences
        assertEquals(AegisThemeMode.DARK, st.themeMode)
        assertEquals(AppLanguageMode.SIMPLIFIED_CHINESE, st.appLanguageMode)
        assertEquals(3, st.selectedTab)

        // Uninstall Intent uses ACTION_DELETE + EXTRA_RETURN_RESULT without FLAG_ACTIVITY_NEW_TASK
        assertEquals(Intent.ACTION_DELETE, payload.deleteIntent.action)
        assertEquals("package:io.github.beingnoability.aegisbox.github", payload.deleteIntent.dataString)
        assertTrue(payload.deleteIntent.getBooleanExtra(Intent.EXTRA_RETURN_RESULT, false))
        assertEquals(0, payload.deleteIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun preservesControlTokenWhenOrphanUncaughtOrPartialDiskWipe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val realVault = VaultManager(tmp.newFolder("files_partial"), tmp.newFolder("cache_partial"))
        val partialVault = object : VaultStore by realVault {
            override fun wipeAllVaultData(): VaultWipeResult =
                VaultWipeResult(allDeleted = false, remainingPaths = listOf("/vault/instances/inst_1/rootfs.img"))
        }

        val tokenWiped = AtomicBoolean(false)
        val events = mutableListOf<String>()
        val stateFlow = MutableStateFlow(AegisUiState(daemonConnected = false))

        val coordinator = TracelessUninstallCoordinator(
            packageName = "io.github.beingnoability.aegisbox.github",
            scope = this,
            stateFlow = stateFlow,
            wipeEpoch = AtomicLong(0L),
            daemon = RecordingUninstallDaemon(DaemonShutdownOutcome.NO_PEER_CONNECTED_ON_LOCK, events),
            vault = partialVault,
            secretVault = RecordingSecretVault(events),
            onCancelActiveOperations = {},
            onStopLocalRuntime = {},
            onWipeControlToken = { tokenWiped.set(true) },
            onResetSubControllers = {},
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        var delivered: TracelessUninstallPayload? = null
        coordinator.prepareTracelessUninstall { delivered = it }
        advanceUntilIdle()

        assertNotNull(delivered)
        assertFalse("ctrl_token must be preserved when orphan daemon/residuals remain", tokenWiped.get())
        assertFalse(delivered!!.wipeResult.allDeleted)
        val banner = stateFlow.value.statusBanner as? UiText.Res
        assertNotNull(banner)
        assertEquals(R.string.msg_uninstall_partial_warning, banner!!.resId)
        assertEquals(listOf(1), banner.args)
    }

    @Test
    fun fallbackIntentAndActivityResultDispatchCoverCancelAndOemRejection() {
        val fallback = TracelessUninstallCoordinator.buildAppDetailsFallbackIntent("io.github.beingnoability.aegisbox.github")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, fallback.action)
        assertEquals("package:io.github.beingnoability.aegisbox.github", fallback.dataString)
        assertTrue((fallback.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        var cancelled = 0
        var fallbacks = 0
        handleUninstallActivityResult(Activity.RESULT_OK, false, { cancelled++ }, { fallbacks++ })
        assertEquals(0, cancelled)
        assertEquals(0, fallbacks)

        handleUninstallActivityResult(Activity.RESULT_CANCELED, false, { cancelled++ }, { fallbacks++ })
        assertEquals(1, cancelled)
        assertEquals(0, fallbacks)

        // When residuals exist, do not overwrite partial warning banner with cancel message
        handleUninstallActivityResult(Activity.RESULT_CANCELED, true, { cancelled++ }, { fallbacks++ })
        assertEquals(1, cancelled)
        assertEquals(0, fallbacks)

        // PackageInstaller RESULT_FIRST_USER triggers App Info fallback
        handleUninstallActivityResult(Activity.RESULT_FIRST_USER, false, { cancelled++ }, { fallbacks++ })
        assertEquals(1, cancelled)
        assertEquals(1, fallbacks)
    }

    private class RecordingSecretVault(private val events: MutableList<String>) : SecretVault {
        override fun resolveContainerEnv(cfg: OciContainerConfig): List<String> = emptyList()
        override fun getContainerSecrets(containerId: Int): Map<String, String> = emptyMap()
        override fun setContainerSecrets(containerId: Int, secrets: Map<String, String>) {}
        override fun deleteContainerSecrets(containerId: Int) {}
        override fun listRegistryCredentials(): List<RegistryCredSummary> = emptyList()
        override fun getRegistryCredential(host: String, effectivePort: Int): Pair<String, String>? = null
        override fun saveRegistryCredential(rawHost: String, username: String, password: String): String = ""
        override fun deleteRegistryCredential(hostPortKey: String) {}
        override fun wipeKeystoreKey() {
            events.add("wipe_secret_key")
        }
    }

    private class RecordingUninstallDaemon(
        private val outcome: DaemonShutdownOutcome,
        private val events: MutableList<String>,
    ) : DaemonGateway {
        override val isConnected: Boolean = true
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun listInstances(): List<LiveInstanceStatus> = emptyList()
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun createPod(
            podId: String,
            name: String,
            dnsPort: Int,
            proxyUrl: String?,
            netRelaySockPath: String?,
            netRelayToken: String?,
        ): LivePodStatus = LivePodStatus(podId, name, 0, emptyList(), emptyList())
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
        override fun startOciContainer(
            cfg: OciContainerConfig,
            dnsPort: Int,
            proxyUrl: String?,
            vaultMgr: VaultStore,
            resolvedEnv: List<String>,
            netRelaySockPath: String?,
            netRelayToken: String?,
            timezone: String?,
            tzPosix: String?,
        ) {}
        override fun startInstance(
            cfg: InstanceConfig,
            dnsPort: Int,
            audioToken: String?,
            driverOverlayDir: String?,
            sudoToken: String?,
            proxyUrl: String?,
            ociCtlToken: String?,
            timezone: String?,
            tzPosix: String?,
            netRelaySockPath: String?,
            netRelayToken: String?,
            publishedPorts: List<OciPortConfig>,
        ) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun setPowerProfile(id: Int, profile: String) {}
        override fun exportBackupToStream(cfg: InstanceConfig, output: java.io.OutputStream, onBytes: (Long) -> Unit): BackupManifestDto =
            BackupManifestDto(name = "t", distro = "t")
        override fun importBackupFromStream(imagePath: String, input: java.io.InputStream, onBytes: (Long) -> Unit): BackupManifestDto =
            BackupManifestDto(name = "t", distro = "t")
        override fun createCheckpoint(deltaPath: String, label: String) {}
        override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
        override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String = ""
        override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> = emptyList()
        override fun exportExchangeFileToStream(
            id: Int,
            guestFilename: String,
            out: java.io.OutputStream,
            onProgress: (Long) -> Unit,
        ): ExchangeExportResult = ExchangeExportResult()
        override fun launchPresenter(
            id: Int,
            displaySockPath: String,
            width: Int,
            height: Int,
            token: String,
            testPattern: Boolean,
            refreshHz: Int,
            dpi: Int,
        ): String = ""
        override fun stopPresenter(id: Int) {}
        override fun stopInstance(id: Int) {}
        override fun freezeInstance(id: Int) {}
        override fun thawInstance(id: Int) {}
        override fun trimInstance(id: Int): StorageOpResultDto = StorageOpResultDto()
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult =
            DaemonExecResult(0, "", "")
        override fun openExecStream(
            id: Int,
            laneB: Boolean,
            argv: List<String>,
            cwd: String,
            exclusive: Boolean,
            onLine: (String, Boolean) -> Unit,
            onExit: (Int) -> Unit,
        ): ExecStreamHandle = throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(
            id: Int,
            cols: Int,
            rows: Int,
            onOutputBytes: (ByteArray) -> Unit,
            onExit: (Int) -> Unit,
        ): PtyHandle = throw UnsupportedOperationException()
        override fun shutdownDaemon() {
            events.add("shutdown_daemon")
        }
        override fun shutdownDaemonOrCatchOrphan(catchTimeoutMs: Long): DaemonShutdownOutcome {
            events.add("shutdown_daemon")
            return outcome
        }
        override fun closeLocalServer() {}
    }
}
