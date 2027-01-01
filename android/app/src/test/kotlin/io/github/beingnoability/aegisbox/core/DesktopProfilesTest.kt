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
        val forbidden = listOf("lightdm", "sddm", "gdm", "xfce4-screensaver", "light-locker", "xscreensaver", "xfce4-power-manager", "papirus-icon-theme")
        for (spec in DesktopProfiles.ALL) {
            val script = DesktopProfiles.installProfileScript(spec.id)
            for (pkg in forbidden) {
                assertFalse("Profile ${spec.id} install script must never install $pkg", script.contains(pkg))
            }
            assertTrue("ca-certificates missing for ${spec.id}", script.contains("ca-certificates"))
            assertTrue("Failure cleanup trap missing for ${spec.id}", script.contains("trap cleanup_on_fail EXIT") && script.contains("pacman -Scc --noconfirm") && script.contains("apt-get clean"))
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
            assertTrue("apt Pipeline-Depth=0 and Retries=3 missing for ${spec.id}", script.contains("-o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3"))
            assertTrue("apt partial archive cleanup missing for ${spec.id}", script.contains("/var/cache/apt/archives/partial/*"))
            assertTrue("Arch pacman -Syu missing for ${spec.id}", script.contains("pacman -Syu --noconfirm"))
            assertTrue("Success sentinel missing for ${spec.id}", script.contains("AEGIS_DESKTOP_INSTALL_OK:${spec.id}"))
            assertTrue("CJK font missing on Deb/Ubu for ${spec.id}", script.contains("fonts-wqy-microhei"))
            assertTrue("CJK font missing on Arch for ${spec.id}", script.contains("wqy-microhei"))
            assertTrue("CJK font missing on Alpine for ${spec.id}", script.contains("font-wqy-zenhei"))
        }
    }

    @Test
    fun openboxIncludesLightweightCjkFontsWithoutAlpineNotoCjkFallback() {
        val openbox = DesktopProfiles.installProfileScript(DesktopProfiles.ID_OPENBOX)
        assertTrue("Openbox Deb/Ubu must include fonts-wqy-microhei", openbox.contains("fonts-wqy-microhei"))
        assertTrue("Openbox Arch must include wqy-microhei", openbox.contains("wqy-microhei"))
        assertTrue("Openbox Alpine must include font-wqy-zenhei", openbox.contains("font-wqy-zenhei"))
        assertTrue(
            "Openbox Alpine must install font-wqy-zenhei best-effort without fallback",
            openbox.contains("apk add --no-cache font-wqy-zenhei 2>/dev/null || true"),
        )
        assertFalse("Openbox must never fall back to heavyweight font-noto-cjk on Alpine", openbox.contains("font-noto-cjk"))

        for (profileId in listOf(DesktopProfiles.ID_XFCE, DesktopProfiles.ID_LXQT)) {
            val script = DesktopProfiles.installProfileScript(profileId)
            assertTrue(
                "$profileId Alpine must retain font-noto-cjk fallback",
                script.contains("apk add --no-cache font-wqy-zenhei 2>/dev/null || apk add --no-cache font-noto-cjk 2>/dev/null || true"),
            )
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
            assertTrue("Must verify managed DE leader PID liveness for ${spec.id}", script.contains("kill -0 \"\$de_pgid\""))
            assertTrue("Must probe X11 socket directly without requiring xsetroot for ${spec.id}", script.contains("[ -S /tmp/.X11-unix/X0 ]"))
            assertTrue("Must apply Xft.dpi for ${spec.id}", script.contains("Xft.dpi: 120"))
            assertFalse("Must never use dbus-run-session (abstract socket blocked on L3)", script.contains("dbus-run-session"))
            if (spec.id == DesktopProfiles.ID_XFCE) {
                assertTrue("XMLEOF must sit at column 0 for xfce", lines.any { it == "XMLEOF" })
                assertTrue("xfwm4 compositing must default false", script.contains("use_compositing\" type=\"bool\" value=\"false\""))
                assertTrue("Path-based dbus-daemon missing for xfce", script.contains("dbus-daemon --session --address=\"unix:path="))
                assertTrue("xfconf-query Xft/DPI sync missing for xfce startup", script.contains("xfconf-query -c xsettings -p /Xft/DPI"))
                assertTrue("startxfce4 missing", script.contains("exec startxfce4"))
            }
            val liveDpiScript = DesktopProfiles.applyRuntimeDpiCursorScript(120, 32)
            assertTrue("Runtime DPI script must merge xrdb", liveDpiScript.contains("xrdb -merge") && liveDpiScript.contains("Xft.dpi: 120"))
            assertTrue("Runtime DPI script must sync Xfce4 xfconf-query over path bus", liveDpiScript.contains("/run/user/\$(id -u)") && liveDpiScript.contains("xfconf-query -c xsettings -p /Xft/DPI -s 120"))
            val defaultStart = DesktopProfiles.startDesktopSessionScript(spec.id, dpi = 96, cursorSize = 24)
            assertTrue("Default startup must honor user ~/.Xresources", defaultStart.contains("\$HOME/.Xresources"))
            assertTrue("Default startup must not clobber existing xrdb Xft.dpi", defaultStart.contains("xrdb -query 2>/dev/null | grep -qi '^Xft\\.dpi:'"))
            if (spec.id == DesktopProfiles.ID_XFCE) {
                assertTrue("Default XFCE startup must only seed missing /Xft/DPI", defaultStart.contains("xfconf-query -c xsettings -p /Xft/DPI >/dev/null 2>&1 ||"))
                assertFalse("Default XFCE startup must not force-overwrite existing /Xft/DPI", defaultStart.contains("xfconf-query -c xsettings -p /Xft/DPI -s 96"))
            }
            val defaultRuntime = DesktopProfiles.applyRuntimeDpiCursorScript(96, 24)
            assertTrue("Default runtime script must preserve existing xrdb Xft.dpi", defaultRuntime.contains("xrdb -query 2>/dev/null | grep -qi '^Xft\\.dpi:'"))
            assertFalse("Default runtime script must not force-overwrite existing /Xft/DPI", defaultRuntime.contains("xfconf-query -c xsettings -p /Xft/DPI -s 96"))
            if (spec.id == DesktopProfiles.ID_LXQT) {
                assertTrue("LXQt window_manager=openbox missing", script.contains("window_manager=openbox"))
                assertTrue("LXQt icon theme lxqt.conf missing", script.contains("lxqt.conf") && script.contains("icon_theme="))
                assertTrue("LXQt panel.conf quicklaunch pre-population missing", script.contains("panel.conf") && script.contains("quicklaunch"))
                assertTrue("LXQt panel.conf must use worldclock plugin (not removed clock)", script.contains("statusnotifier, worldclock"))
                assertFalse("LXQt panel.conf must not reference removed legacy clock plugin", script.contains("statusnotifier, clock"))
                for (plugin in listOf("mainmenu", "taskbar", "tray", "statusnotifier", "worldclock")) {
                    assertTrue(
                        "LXQt panel.conf missing explicit [$plugin] type=$plugin section",
                        script.contains("[$plugin]\\ntype=$plugin"),
                    )
                }
                assertTrue("Path-based dbus-daemon missing for lxqt", script.contains("dbus-daemon --session --address=\"unix:path="))
                assertTrue("startlxqt missing", script.contains("exec startlxqt"))
            }
        }
        val lxqtInstall = DesktopProfiles.installProfileScript(DesktopProfiles.ID_LXQT)
        assertTrue("LXQt Alpine/Debian tango-icon-theme missing", lxqtInstall.contains("tango-icon-theme"))
        assertTrue("LXQt Arch breeze-icons missing", lxqtInstall.contains("breeze-icons"))
        val mainApkLine = lxqtInstall.lines().first { it.trim().startsWith("apk add --no-cache ca-certificates") }
        assertFalse("lxqt-themes must not be in mandatory Alpine apk add line: $mainApkLine", mainApkLine.contains("lxqt-themes"))
        assertTrue(
            "lxqt-themes must remain in best-effort Alpine install line",
            lxqtInstall.contains("apk add --no-cache lxqt-themes 2>/dev/null || true"),
        )
        assertTrue("Probe script must emit FREE_INODES", DesktopProfiles.probeGuestDesktopEnvScript().contains("FREE_INODES="))
    }

    @Test
    fun lxqtAptProfileAvoidsUpstreamDevBloatAndGatesQt6SvgByLdd() {
        assertEquals(350, DesktopProfiles.specFor(DesktopProfiles.ID_LXQT).approxDownloadMb)
        val script = DesktopProfiles.installProfileScript(DesktopProfiles.ID_LXQT)
        val aptMainLine = script.lines().first {
            it.trim().startsWith("apt-get") && it.contains("install -y --no-install-recommends ca-certificates")
        }
        assertFalse("LXQt apt line must NOT pull lxqt-core meta-package: $aptMainLine", aptMainLine.contains("lxqt-core"))
        assertFalse("LXQt apt line must NOT pull xdg-desktop-portal-lxqt: $aptMainLine", script.contains("xdg-desktop-portal-lxqt"))
        for (pkg in listOf(
            "lxqt-session", "lxqt-panel", "lxqt-config", "lxqt-qtplugin", "lxqt-runner",
            "lxqt-themes", "lxqt-notificationd", "lxqt-globalkeys", "openbox", "qterminal", "pcmanfm-qt",
        )) {
            assertTrue("LXQt apt main line missing required pkg $pkg", aptMainLine.contains(pkg))
        }
        val qt6GateIdx = script.indexOf("if ldd \"\$(command -v lxqt-panel)\" 2>/dev/null | grep -qi libQt6; then")
        val qt6PkgIdx = script.indexOf("qt6-svg-plugins libqt6svg6")
        val elseIdx = script.indexOf("  else\n    apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends libqt5svg5")
        assertTrue("Missing ldd libQt6 runtime gate in LXQt apt script", qt6GateIdx >= 0)
        assertTrue("libqt6svg6 must appear strictly after libQt6 ldd gate", qt6PkgIdx > qt6GateIdx)
        assertTrue("libqt5svg5 fallback must sit in the else branch after libqt6svg6", elseIdx > qt6PkgIdx)
    }

    @Test
    fun apt300GetLinesAdvanceSmoothlyPast140WithoutFlatlining() {
        var prog = DesktopInstallProgress(DesktopInstallStage.UPDATING_INDEX, 0.20f, "")
        prog = DesktopProfiles.parseProgressLine("AEGIS_STAGE:DOWNLOADING", prog)
        var p140 = 0f
        for (i in 1..300) {
            val next = DesktopProfiles.parseProgressLine("Get:$i http://archive.ubuntu.com/ubuntu noble/universe pkg-$i", prog)
            assertEquals(DesktopInstallStage.DOWNLOADING, next.stage)
            assertEquals(i, next.pkgCount)
            assertTrue("Get:$i must strictly advance progress (${next.progress} <= ${prog.progress})", next.progress > prog.progress)
            if (i == 140) p140 = next.progress
            prog = next
        }
        assertTrue("At #140 progress ($p140) should not already be flatlined near 0.68", p140 in 0.45f..0.60f)
        assertTrue("Progress from #140 ($p140) to #300 (${prog.progress}) should visibly advance", (prog.progress - p140) >= 0.08f)
        assertEquals(300, prog.pkgCount)
    }

    @Test
    fun asymptoticProgressLogsAcross250LinesStayStrictlyMonotonicWithNoStall() {
        fun verifyLog(label: String, lines: List<String>) {
            var prog = DesktopInstallProgress(DesktopInstallStage.PREPARING, 0.06f, "")
            var stallRun = 0
            for ((idx, line) in lines.withIndex()) {
                val next = DesktopProfiles.parseProgressLine(line, prog)
                assertTrue("$label line $idx regressed: ${next.progress} < ${prog.progress}", next.progress >= prog.progress)
                if (next.progress > prog.progress) {
                    stallRun = 0
                } else {
                    stallRun++
                    assertTrue("$label stalled >15 consecutive lines at idx=$idx ($line, p=${next.progress})", stallRun <= 15)
                }
                prog = next
            }
            assertTrue("$label final progress ${prog.progress} should reach >= 0.90", prog.progress >= 0.90f)
        }

        val aptLines = buildList {
            add("AEGIS_STAGE:PREPARING")
            add("AEGIS_STAGE:UPDATING_INDEX")
            repeat(5) { add("Hit:$it http://deb.debian.org/debian trixie InRelease") }
            add("AEGIS_STAGE:DOWNLOADING")
            repeat(95) { add("Get:${it + 1} http://deb.debian.org/debian trixie/main pkg-$it") }
            repeat(80) { add("Unpacking pkg-$it (1.0) ...") }
            repeat(70) { add("Setting up pkg-$it (1.0) ...") }
            add("AEGIS_STAGE:CONFIGURING")
        }
        verifyLog("apt-250", aptLines)

        val apkLines = buildList {
            add("AEGIS_STAGE:PREPARING")
            add("AEGIS_STAGE:UPDATING_INDEX")
            add("fetch https://dl-cdn.alpinelinux.org/alpine/v3.21/main/x86_64/APKINDEX.tar.gz")
            add("AEGIS_STAGE:INSTALLING")
            for (i in 1..250) add("($i/250) Installing pkg-$i (1.0-r0)")
            add("AEGIS_STAGE:CONFIGURING")
        }
        verifyLog("apk-250", apkLines)

        val pacmanLines = buildList {
            add("AEGIS_STAGE:PREPARING")
            add("AEGIS_STAGE:UPDATING_INDEX")
            add(":: Synchronizing package databases...")
            add("AEGIS_STAGE:DOWNLOADING")
            repeat(100) { add("downloading pkg-$it-1.0-x86_64.pkg.tar.zst...") }
            for (i in 1..150) add("($i/150) installing pkg-$i")
            add("AEGIS_STAGE:CONFIGURING")
        }
        verifyLog("pacman-250", pacmanLines)
    }

    @Test
    fun parsesGuestProbeAndPackageManagerProgressMonotonically() {
        val probe = DesktopProfiles.parseGuestProbeOutput(
            """
            INSTALLED=openbox,xfce,unknown_de,
            FREE_MB=12450
            FREE_INODES=262144
            PM=apt
            """.trimIndent()
        )
        assertEquals(setOf("openbox", "xfce"), probe.installedProfiles)
        assertEquals(12450L, probe.freeMb)
        assertEquals(262144L, probe.freeInodes)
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
        aptProg = DesktopProfiles.parseProgressLine("Get:1 http://archive.ubuntu.com/ubuntu noble-updates/main amd64 Packages [1597 kB]", aptProg)
        assertEquals(DesktopInstallStage.UPDATING_INDEX, aptProg.stage)
        assertEquals(0, aptProg.pkgCount)
        aptProg = DesktopProfiles.parseProgressLine("Get:12 http://archive.ubuntu.com/ubuntu noble/universe xfwm4", aptProg)
        assertEquals(DesktopInstallStage.DOWNLOADING, aptProg.stage)
        assertEquals(1, aptProg.pkgCount)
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
        var probeFreeInodes = 200_000L
        var probePm = "apt"
        var hostSnapshot = HostStorageSnapshot(
            totalBytes = 128L * DiskStorageStats.GIB,
            availBytes = 12_500L * DiskStorageStats.MIB, // only ~500 MB above 12 GiB reserve (< 1024 MB for xfce!)
            reserveBytes = 12L * DiskStorageStats.GIB,
        )

        val fakeDaemon = object : StubDaemonForDe() {
            override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult {
                return DaemonExecResult(0, "INSTALLED=openbox,\nFREE_MB=$probeFreeMb\nFREE_INODES=$probeFreeInodes\nPM=$probePm\n", "")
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

        // 3. Unknown package manager -> typed UnsupportedPackageManager (allows seamless Raw X11 fallback!)
        probeFreeMb = 4096L
        probePm = "unknown"
        val badPm = controller.installProfileSuspend(cfg.id, "xfce")
        assertEquals(DesktopInstallOutcome.UnsupportedPackageManager, badPm)

        // 3b. Insufficient free inodes (< 45,000 for XFCE/LXQt) -> rejected pre-flight!
        probePm = "apt"
        probeFreeInodes = 12_000L
        val lowInodes = controller.installProfileSuspend(cfg.id, "xfce")
        assertTrue("Expected Failed on low inodes, got $lowInodes", lowInodes is DesktopInstallOutcome.Failed)
        assertTrue(maintenanceIds.isEmpty())

        // 4. Sufficient space + inodes + apt -> streams, trims, refreshes XKB, persists profile, clears maintenance flag & error
        probeFreeInodes = 120_000L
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

    @Test
    fun audioInstallAndSessionScriptsEnforceDistroAgnosticPulseAudioAndTokenIsolation() {
        for (spec in DesktopProfiles.ALL) {
            val install = DesktopProfiles.installProfileScript(spec.id)
            assertTrue("Alpine pulseaudio missing for ${spec.id}", install.contains("pulseaudio"))
            assertTrue("Alpine best-effort alsa-plugins-pulse missing for ${spec.id}", install.contains("alsa-plugins-pulse"))
            assertTrue("Debian/Ubuntu best-effort libasound2-plugins missing for ${spec.id}", install.contains("libasound2-plugins"))
            assertTrue(
                "Arch pipewire-pulse conflict guard missing for ${spec.id}",
                install.contains("if ! command -v pipewire-pulse") && install.contains("pulseaudio-alsa"),
            )

            val start = DesktopProfiles.startDesktopSessionScript(spec.id)
            assertTrue("PULSE_SERVER path socket export missing for ${spec.id}", start.contains("export PULSE_SERVER=\"unix:\$PULSE_SOCK\""))
            assertTrue("PULSE_CLIENTCONFIG export missing for ${spec.id}", start.contains("export PULSE_CLIENTCONFIG=\"\$PULSE_DIR/client.conf\""))
            assertTrue("client.conf must disable shm, memfd, and autospawn for ${spec.id}", start.contains("autospawn = no") && start.contains("daemon-binary = /bin/true") && start.contains("enable-shm = no") && start.contains("enable-memfd = no"))
            assertTrue("module-pipe-sink pacing & suspend-on-idle missing for ${spec.id}", start.contains("use_system_clock_for_timing=yes") && start.contains("module-suspend-on-idle timeout=2") && start.contains("sink_properties=device.description=AegisBox_Audio"))
            assertTrue("pulseaudio container flags missing for ${spec.id}", start.contains("env -u LD_PRELOAD pulseaudio") && start.contains("--disable-shm=yes") && start.contains("--realtime=no") && start.contains("--high-priority=no") && start.contains("--use-pid-file=no") && start.contains("--disallow-exit=yes"))
            assertTrue("Multiarch .asoundrc managed guard missing for ${spec.id}", start.contains("libasound_module_pcm_pulse.so") && start.contains("# AegisBox managed"))
            assertTrue("Non-blocking AEGIS_AUDIO_UNAVAILABLE sentinel missing for ${spec.id}", start.contains(DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE))

            val bridgeIdx = start.indexOf("/run/aegis/bin/aegis-init --audio-bridge")
            val unsetIdx = start.indexOf("unset AEGIS_AUDIO_TOKEN")
            val pulseIdx = start.indexOf("env -u LD_PRELOAD pulseaudio")
            assertTrue("aegis-init --audio-bridge must launch BEFORE unset AEGIS_AUDIO_TOKEN for ${spec.id}", bridgeIdx in 0 until unsetIdx)
            assertTrue("unset AEGIS_AUDIO_TOKEN must run BEFORE pulseaudio and DE for ${spec.id}", unsetIdx in 0 until pulseIdx)
        }
    }

    @Test
    fun customXinitrcAndRawX11SessionScriptsAreDistroAgnosticAndPosixClean() {
        val checkXinit = DesktopCustomSessionScripts.checkXinitrcScript()
        assertTrue(checkXinit.contains("[ -f \"\$HOME/.xinitrc\" ] && [ -s \"\$HOME/.xinitrc\" ]"))

        val xinit = DesktopCustomSessionScripts.startXinitrcSessionScript(dpi = 144, cursorSize = 32)
        assertTrue(xinit.contains("[ -S /tmp/.X11-unix/X0 ]"))
        assertTrue(xinit.contains("head -n 1 \"\$HOME/.xinitrc\""))
        assertFalse("Must use POSIX head -n 1, never BusyBox-unsafe head -c", xinit.contains("head -c"))
        assertTrue(xinit.contains("unset AEGIS_AUDIO_TOKEN"))
        assertTrue(xinit.contains("kill -0 -\"\$de_pgid\""))
        assertTrue(xinit.contains(DesktopCustomSessionScripts.SENTINEL_XINITRC_LAUNCHED))

        val raw = DesktopCustomSessionScripts.startRawX11SessionScript(dpi = 96, cursorSize = 24)
        assertTrue(raw.contains("[ -S /tmp/.X11-unix/X0 ]"))
        assertTrue(raw.contains("command -v pulseaudio"))
        assertTrue(raw.contains(DesktopCustomSessionScripts.SENTINEL_RAW_LAUNCHED))
        assertFalse("Raw X11 must not fail if no WM/daemon stays resident", raw.contains("session exited immediately"))
    }

    @Test
    fun installProfileScriptWiresZhCnLocaleSetupAndOmitsItForDefaultCUtf8() {
        val expectedAlpineLang = mapOf(
            DesktopProfiles.ID_OPENBOX to "openbox-lang",
            DesktopProfiles.ID_XFCE to "xfce4-panel-lang",
            DesktopProfiles.ID_LXQT to "lxqt-panel-lang",
        )
        for (spec in DesktopProfiles.ALL) {
            val enScript = DesktopProfiles.installProfileScript(spec.id)
            assertFalse("Default C.UTF-8 must omit dpkg locale guard for ${spec.id}", enScript.contains("99-aegis-locale-include"))
            assertFalse("Default C.UTF-8 must omit Ubuntu langpacks for ${spec.id}", enScript.contains("language-pack-zh-hans"))
            assertFalse("Default C.UTF-8 must omit zh_CN.UTF-8 for ${spec.id}", enScript.contains("zh_CN.UTF-8"))
            assertFalse("Default C.UTF-8 must omit Alpine musl-locales for ${spec.id}", enScript.contains("musl-locales"))
            assertFalse("Default C.UTF-8 must omit Alpine DE -lang for ${spec.id}", enScript.contains(expectedAlpineLang.getValue(spec.id)))

            val zhScript = DesktopProfiles.installProfileScript(spec.id, DistroLocaleScripts.LOCALE_ZH_CN)
            assertTrue("zh_CN must include dpkg locale guard for ${spec.id}", zhScript.contains("99-aegis-locale-include"))
            assertTrue("zh_CN must include Ubuntu langpacks for ${spec.id}", zhScript.contains("language-pack-zh-hans language-pack-gnome-zh-hans"))
            assertTrue("zh_CN must run locale-gen for ${spec.id}", zhScript.contains("locale-gen zh_CN.UTF-8 || locale-gen"))
            assertTrue("zh_CN must install Alpine musl-locales for ${spec.id}", zhScript.contains("musl-locales"))
            assertTrue("zh_CN must install targeted Alpine -lang for ${spec.id}", zhScript.contains(expectedAlpineLang.getValue(spec.id)))
            assertFalse("zh_CN must NEVER run apk add lang for ${spec.id}", zhScript.contains("apk add lang"))
            assertFalse("zh_CN must NEVER run apk add --no-cache lang for ${spec.id}", zhScript.contains("apk add --no-cache lang"))

            val aptUpdateCount = Regex("apt-get [^\\n]* update").findAll(zhScript).count()
            assertEquals("apt-get update must not run twice for ${spec.id}", 1, aptUpdateCount)
            val dpkgGuardIdx = zhScript.indexOf("99-aegis-locale-include")
            val mainAptInstallIdx = zhScript.indexOf("install -y --no-install-recommends ca-certificates")
            assertTrue("dpkg locale include guard must precede desktop apt install for ${spec.id}", dpkgGuardIdx in 0 until mainAptInstallIdx)
        }
    }

    @Test
    fun installScriptsIncludeVulkanLoaderAndXcbDri3RuntimePackagesAcrossAllProfiles() {
        val requiredApk = listOf("mesa-egl", "vulkan-loader", "libxcb", "libxshmfence", "libx11")
        val requiredApt = listOf(
            "libegl-mesa0", "libvulkan1", "libxcb-dri3-0", "libxcb-present0",
            "libxcb-sync1", "libxcb-shm0", "libxcb-randr0", "libxcb-xfixes0",
            "libxshmfence1", "libx11-xcb1",
        )
        val requiredPacman = listOf("vulkan-icd-loader", "libxcb", "libxshmfence")

        for (spec in DesktopProfiles.ALL) {
            val script = DesktopProfiles.installProfileScript(spec.id)
            val apkLine = script.lines().first { it.trim().startsWith("apk add --no-cache ca-certificates") }
            val aptLine = script.lines().first {
                it.trim().startsWith("apt-get") && it.contains("install -y --no-install-recommends ca-certificates")
            }
            for (pkg in requiredApk) {
                assertTrue("Alpine ${spec.id} missing $pkg in: $apkLine", apkLine.contains(pkg))
            }
            for (pkg in requiredApt) {
                assertTrue("Deb/Ubu ${spec.id} missing $pkg in: $aptLine", aptLine.contains(pkg))
            }
            for (pkg in requiredPacman) {
                assertTrue("Arch ${spec.id} missing $pkg", script.contains(pkg))
            }
        }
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
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?, timezone: String?, tzPosix: String?) {}
        override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?, timezone: String?, tzPosix: String?, netRelaySockPath: String?, netRelayToken: String?, publishedPorts: List<OciPortConfig>) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun updateInstanceLocale(id: Int, locale: String?): Boolean = true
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
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult = DaemonExecResult(0, "", "")
        override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle = throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
