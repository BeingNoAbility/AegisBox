package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.ui.DesktopInstallController
import io.github.beingnoability.aegisbox.ui.DesktopInstallOutcome
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DesktopProfilesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun profileRegistryNormalizesIdsAndExposesThreeOrthogonalTiers() {
        assertEquals(listOf("openbox", "xfce", "lxqt"), DesktopProfiles.ALL.map { it.id })
        assertEquals("openbox", DesktopProfiles.normalizeId(null))
        assertEquals("openbox", DesktopProfiles.normalizeId("gnome"))
        assertEquals("xfce", DesktopProfiles.normalizeId(" XFCE "))
        assertEquals("lxqt", DesktopProfiles.normalizeId("LXQt"))
        assertFalse(DesktopProfiles.specFor("openbox").needsDbus)
        assertTrue(DesktopProfiles.specFor("xfce").needsDbus)
        assertTrue(DesktopProfiles.specFor("lxqt").needsDbus)
    }

    @Test
    fun installScriptsEnforceNoDisplayManagersNoScreenLockersZeroPgrepAndMultiDistroRepos() {
        val forbidden = listOf("lightdm", "sddm", "gdm", "xfce4-screensaver", "light-locker", "xscreensaver", "xfce4-power-manager")
        for (spec in DesktopProfiles.ALL) {
            val script = DesktopProfiles.installProfileScript(spec.id)
            for (pkg in forbidden) {
                assertFalse("Profile ${spec.id} install script must never install $pkg", script.contains(pkg))
            }
            assertFalse("Must use /proc/[0-9]*/comm instead of pgrep (minimal rootfs lacks procps)", script.contains("pgrep"))
            assertTrue("Must scan /proc/[0-9]*/comm for active pkg managers", script.contains("/proc/[0-9]*/comm"))
            assertTrue("Alpine community enablement missing for ${spec.id}", script.contains("/etc/apk/repositories") && script.contains("community"))
            assertTrue(
                "Alpine apk fail-closed pkg+binary verification missing for ${spec.id}",
                script.contains("apk_rc=") && script.contains("apk info -e") && script.contains("exit \"\$apk_rc\""),
            )
            assertTrue("Debian/Ubuntu policy-rc.d guard missing for ${spec.id}", script.contains("/usr/sbin/policy-rc.d") && script.contains("exit 101"))
            assertTrue("Ubuntu universe enablement missing for ${spec.id}", script.contains("ubuntu.sources") && script.contains("universe"))
            assertTrue("apt --no-install-recommends missing for ${spec.id}", script.contains("--no-install-recommends"))
            assertTrue("Arch pacman -Syu missing for ${spec.id}", script.contains("pacman -Syu --noconfirm"))
            assertTrue("Success sentinel missing for ${spec.id}", script.contains("AEGIS_DESKTOP_INSTALL_OK:${spec.id}"))
            if (spec.id != DesktopProfiles.ID_OPENBOX) {
                assertTrue("CJK font missing on Deb/Ubu for ${spec.id}", script.contains("fonts-wqy-microhei"))
                assertTrue("CJK font missing on Arch for ${spec.id}", script.contains("wqy-microhei"))
                assertTrue("CJK font missing on Alpine for ${spec.id}", script.contains("font-wqy-zenhei"))
            }
        }
    }

    @Test
    fun startScriptsHaveUnindentedHeredocTerminatorsPathDbusPgidIsolationAndLivenessCheck() {
        for (spec in DesktopProfiles.ALL) {
            val script = DesktopProfiles.startDesktopSessionScript(spec.id, dpi = 120)
            val lines = script.lines()
            assertTrue("AELAUNCHEOF must sit at column 0 for ${spec.id}", lines.any { it == "AELAUNCHEOF" })
            assertTrue("Must disable DPMS/screensaver for ${spec.id}", script.contains("xset s off -dpms"))
            assertTrue("Must record session PGID for ${spec.id}", script.contains("aegis-de.pgid"))
            assertTrue("Must verify post-launch PGID liveness for ${spec.id}", script.contains("kill -0 -\"\$de_pgid\""))
            assertTrue("Must apply Xft.dpi for ${spec.id}", script.contains("Xft.dpi: 120"))
            assertFalse("Must never use dbus-run-session (abstract socket blocked on L3)", script.contains("dbus-run-session"))
            if (spec.id == DesktopProfiles.ID_XFCE) {
                assertTrue("XMLEOF must sit at column 0 for xfce", lines.any { it == "XMLEOF" })
                assertTrue("xfwm4 compositing must default false", script.contains("use_compositing\" type=\"bool\" value=\"false\""))
                assertTrue("Path-based dbus-daemon missing for xfce", script.contains("dbus-daemon --session --address=\"unix:path="))
                assertTrue("startxfce4 missing", script.contains("exec startxfce4"))
            }
            if (spec.id == DesktopProfiles.ID_LXQT) {
                assertTrue("LXQt window_manager=openbox missing", script.contains("window_manager=openbox"))
                assertTrue("Path-based dbus-daemon missing for lxqt", script.contains("dbus-daemon --session --address=\"unix:path="))
                assertTrue("startlxqt missing", script.contains("exec startlxqt"))
            }
        }
    }

    @Test
    fun parsesGuestProbeAndPackageManagerProgressMonotonically() {
        val probe = DesktopProfiles.parseGuestProbeOutput(
            """
            INSTALLED=openbox,xfce,unknown_de,
            FREE_MB=12450
            PM=apt
            """.trimIndent()
        )
        assertEquals(setOf("openbox", "xfce"), probe.installedProfiles)
        assertEquals(12450L, probe.freeMb)
        assertEquals("apt", probe.packageManager)

        var prog = DesktopInstallProgress(DesktopInstallStage.PREPARING, 0.05f, "")
        prog = DesktopProfiles.parseProgressLine("AEGIS_STAGE:UPDATING_INDEX", prog)
        assertEquals(DesktopInstallStage.UPDATING_INDEX, prog.stage)
        val p1 = prog.progress

        prog = DesktopProfiles.parseProgressLine("(10/40) Installing xfce4-panel (4.18)", prog)
        assertEquals(DesktopInstallStage.INSTALLING, prog.stage)
        assertTrue(prog.progress > p1)

        val p2 = prog.progress
        prog = DesktopProfiles.parseProgressLine("(35/40) Installing thunar (4.18)", prog)
        assertTrue(prog.progress > p2)
        // Heuristic fetch line during INSTALLING must NEVER regress stage backwards!
        prog = DesktopProfiles.parseProgressLine("fetch https://dl-cdn.alpinelinux.org/alpine/v3.21/community/x86_64/APKINDEX.tar.gz", prog)
        assertEquals(DesktopInstallStage.INSTALLING, prog.stage)
        assertTrue(prog.progress >= p2)

        // APT & Pacman parsing (and CONFIGURING never dips progress below 0.95)
        var aptProg = DesktopInstallProgress(DesktopInstallStage.UPDATING_INDEX, 0.20f, "")
        aptProg = DesktopProfiles.parseProgressLine("Get:12 http://archive.ubuntu.com/ubuntu noble/universe xfwm4", aptProg)
        assertEquals(DesktopInstallStage.DOWNLOADING, aptProg.stage)
        aptProg = DesktopProfiles.parseProgressLine("Unpacking xfwm4 (4.18.0) ...", aptProg)
        assertEquals(DesktopInstallStage.INSTALLING, aptProg.stage)
        aptProg = DesktopProfiles.parseProgressLine("Setting up xfwm4 (4.18.0) ...", aptProg)
        assertEquals(DesktopInstallStage.CONFIGURING, aptProg.stage)
        val preCfg = DesktopInstallProgress(DesktopInstallStage.CONFIGURING, 0.95f, "")
        assertEquals(0.95f, DesktopProfiles.parseProgressLine("AEGIS_STAGE:CONFIGURING", preCfg).progress, 0.001f)

        var pacProg = DesktopInstallProgress(DesktopInstallStage.UPDATING_INDEX, 0.20f, "")
        pacProg = DesktopProfiles.parseProgressLine("(12/24) installing lxqt-panel", pacProg)
        assertEquals(DesktopInstallStage.INSTALLING, pacProg.stage)
        assertTrue(pacProg.progress >= 0.65f)
    }

    @Test
    fun installControllerPreflightsHostAndGuestSpaceStreamsTrimsAndReleasesMaintenanceFlag() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f_de1"), tempFolder.newFolder("c_de1"))
        val cfg = vault.allocateSparseInstance("deb13", "Debian 13", 16, desktopProfile = "openbox")
        assertEquals("openbox", cfg.desktopProfile)

        val maintenanceIds = ConcurrentHashMap.newKeySet<Int>()
        val stateRef = AtomicReference(DesktopUiState())
        var trimmed = false
        var refreshedXkb = false
        var probeFreeMb = 300L // too small for xfce (needs 800 MB)
        var probePm = "apt"
        var hostSnapshot = HostStorageSnapshot(
            totalBytes = 128L * DiskStorageStats.GIB,
            availBytes = 12_500L * DiskStorageStats.MIB, // only ~500 MB above 12 GiB reserve (< 1024 MB for xfce!)
            reserveBytes = 12L * DiskStorageStats.GIB,
        )

        val fakeDaemon = object : StubDaemonForDe() {
            override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult {
                return DaemonExecResult(0, "INSTALLED=openbox,\nFREE_MB=$probeFreeMb\nPM=$probePm\n", "")
            }

            override fun openExecStream(
                id: Int,
                laneB: Boolean,
                argv: List<String>,
                cwd: String,
                exclusive: Boolean,
                onLine: (String, Boolean) -> Unit,
                onExit: (Int) -> Unit,
            ): ExecStreamHandle {
                assertTrue("Instance must be exempt from screen-off freeze during install", id in maintenanceIds)
                onLine("AEGIS_STAGE:UPDATING_INDEX", false)
                onLine("Get:1 xfwm4", false)
                onLine("Unpacking xfwm4", false)
                onLine("Setting up xfwm4", false)
                onExit(0)
                return object : ExecStreamHandle {
                    override fun cancel() {}
                    override fun awaitExit(timeoutMs: Long): Int = 0
                    override fun close() {}
                }
            }

            override fun trimInstance(id: Int): StorageOpResultDto {
                trimmed = true
                return StorageOpResultDto(reclaimedBytes = 32L * DiskStorageStats.MIB)
            }

            override fun refreshXlorieXkb(id: Int): Boolean {
                refreshedXkb = true
                return true
            }
        }

        val controller = DesktopInstallController(
            daemon = fakeDaemon,
            vault = vault,
            activeMaintenanceIds = maintenanceIds,
            hostStorageProvider = { hostSnapshot },
            updateDesktop = { fn -> stateRef.set(fn(stateRef.get())) },
            onConfigsMutated = {},
            onRefreshTelemetry = {},
        )

        // 1. Insufficient HOST headroom -> rejected pre-flight and scoped strictly to cfg.id!
        val lowHost = controller.installProfileSuspend(cfg.id, "xfce")
        assertTrue(lowHost is DesktopInstallOutcome.Failed)
        assertTrue(stateRef.get().desktopInstallErrorByInstance.containsKey(cfg.id))
        assertFalse(stateRef.get().desktopInstallErrorByInstance.containsKey(999))
        assertTrue(maintenanceIds.isEmpty())

        // 2. Sufficient host headroom, insufficient guest free space -> rejected pre-flight!
        hostSnapshot = HostStorageSnapshot(totalBytes = 128L * DiskStorageStats.GIB, availBytes = 40L * DiskStorageStats.GIB, reserveBytes = 12L * DiskStorageStats.GIB)
        val lowGuest = controller.installProfileSuspend(cfg.id, "xfce")
        assertTrue(lowGuest is DesktopInstallOutcome.Failed)
        assertFalse(trimmed)
        assertTrue(maintenanceIds.isEmpty())

        // 3. Unknown package manager -> rejected pre-flight!
        probeFreeMb = 4096L
        probePm = "unknown"
        val badPm = controller.installProfileSuspend(cfg.id, "xfce")
        assertTrue(badPm is DesktopInstallOutcome.Failed)

        // 4. Sufficient space + apt -> streams, trims, refreshes XKB, persists profile, clears maintenance flag & error
        probePm = "apt"
        val ok = controller.installProfileSuspend(cfg.id, "xfce")
        assertTrue("Expected Installed outcome, got $ok", ok is DesktopInstallOutcome.Installed && ok.xlorieRestarted)
        assertTrue(trimmed)
        assertTrue(refreshedXkb)
        assertTrue("Maintenance flag must always be released in finally", maintenanceIds.isEmpty())
        assertFalse(stateRef.get().desktopInstallErrorByInstance.containsKey(cfg.id))
        assertEquals("xfce", vault.listConfigs().first { it.id == cfg.id }.desktopProfile)
    }

    @Test
    fun installControllerRealInFlightCancelAndSingleFlightBusyPreserveWinnerLock() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f_de2"), tempFolder.newFolder("c_de2"))
        val cfg = vault.allocateSparseInstance("alp", "Alpine 3.21", 8)
        val maintenanceIds = ConcurrentHashMap.newKeySet<Int>()
        val stateRef = AtomicReference(DesktopUiState())

        val streamStarted = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val handleCancelled = AtomicBoolean(false)

        val fakeDaemon = object : StubDaemonForDe() {
            override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult =
                DaemonExecResult(0, "INSTALLED=\nFREE_MB=4000\nPM=apk\n", "")

            override fun openExecStream(
                id: Int,
                laneB: Boolean,
                argv: List<String>,
                cwd: String,
                exclusive: Boolean,
                onLine: (String, Boolean) -> Unit,
                onExit: (Int) -> Unit,
            ): ExecStreamHandle = object : ExecStreamHandle {
                override fun cancel() {
                    handleCancelled.set(true)
                    releaseExit.countDown()
                }
                override fun awaitExit(timeoutMs: Long): Int {
                    streamStarted.countDown()
                    releaseExit.await(5, TimeUnit.SECONDS)
                    return -1
                }
                override fun close() { cancel() }
            }
        }

        val controller = DesktopInstallController(
            daemon = fakeDaemon,
            vault = vault,
            activeMaintenanceIds = maintenanceIds,
            hostStorageProvider = { HostStorageSnapshot(totalBytes = 128L * DiskStorageStats.GIB, availBytes = 40L * DiskStorageStats.GIB, reserveBytes = 12L * DiskStorageStats.GIB) },
            updateDesktop = { fn -> stateRef.set(fn(stateRef.get())) },
            onConfigsMutated = {},
            onRefreshTelemetry = {},
        )

        val winnerJob = async(Dispatchers.IO) { controller.installProfileSuspend(cfg.id, "lxqt") }
        assertTrue("Stream should start promptly", streamStarted.await(3, TimeUnit.SECONDS))
        assertTrue(controller.isInstalling(cfg.id))
        assertTrue(cfg.id in maintenanceIds)

        // Concurrent loser MUST return Busy and MUST NOT strip the winner's activeMaintenanceIds or UI state!
        val loserOutcome = controller.installProfileSuspend(cfg.id, "xfce")
        assertEquals(DesktopInstallOutcome.Busy, loserOutcome)
        assertTrue("Winner maintenance lock must stay intact after concurrent Busy", cfg.id in maintenanceIds)
        assertEquals(cfg.id, stateRef.get().desktopInstallInstanceId)

        // Now trigger REAL in-flight cancellation while awaitExit is blocked!
        assertTrue(controller.cancelInstall(cfg.id))
        val winnerOutcome = winnerJob.await()
        assertEquals(DesktopInstallOutcome.Cancelled, winnerOutcome)
        assertTrue("Underlying ExecStreamHandle.cancel() must be invoked", handleCancelled.get())
        assertTrue("Maintenance lock must be cleared after cancel", maintenanceIds.isEmpty())
        assertFalse(controller.isInstalling(cfg.id))
    }

    private open class StubDaemonForDe : DaemonGateway {
        override val isConnected: Boolean = true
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
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?) {}
        override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun setPowerProfile(id: Int, profile: String) {}
        override fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun createCheckpoint(deltaPath: String, label: String) {}
        override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
        override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String = ""
        override fun launchPresenter(id: Int, displaySockPath: String, width: Int, height: Int, token: String, testPattern: Boolean, refreshHz: Int): String = ""
        override fun stopPresenter(id: Int) {}
        override fun stopInstance(id: Int) {}
        override fun freezeInstance(id: Int) {}
        override fun thawInstance(id: Int) {}
        override fun trimInstance(id: Int): StorageOpResultDto = StorageOpResultDto()
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult = DaemonExecResult(0, "", "")
        override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle = throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
