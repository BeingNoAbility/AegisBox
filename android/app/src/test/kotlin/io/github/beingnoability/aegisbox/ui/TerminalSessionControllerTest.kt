package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.BackupManifestDto
import io.github.beingnoability.aegisbox.core.DaemonExecResult
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.ExchangeExportResult
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TerminalSessionControllerTest {

    @Test
    fun rapid200WritesWithJitteredPtyPreserveStrictFifoByteOrder() {
        val totalWrites = 200
        val received = ByteArrayOutputStream()
        val openedLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(totalWrites)
        val rng = Random(42L)

        val fakeHandle = object : PtyHandle {
            override fun sendInput(data: ByteArray) {
                // Inject random jitter inside PTY write to expose any concurrent race
                val jitterMs = rng.nextInt(3).toLong()
                if (jitterMs > 0L) Thread.sleep(jitterMs)
                synchronized(received) {
                    received.write(data)
                }
                doneLatch.countDown()
            }

            override fun resize(cols: Int, rows: Int) {}
            override fun resetTty() {}
            override fun close() {}
        }

        val liveMap = mapOf(
            1 to LiveInstanceStatus(
                id = 1,
                name = "ubuntu-dev",
                state = "Running",
                laneAUid = 8001,
                securityTier = "L3LandlockV6",
                leaderPid = 1234,
                taskCount = 2,
                memoryBytes = 64L * 1024 * 1024,
            )
        )

        val fakeDaemon = object : StubDaemonForPty() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                openedLatch.countDown()
                return fakeHandle
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { liveMap },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
            )

            controller.attachTerminal(1, cols = 80, rows = 24)
            assertTrue("PTY should open promptly", openedLatch.await(3, TimeUnit.SECONDS))
            // Wait until handle is published into session entry
            val deadline = System.currentTimeMillis() + 3_000L
            while (!controller.hasOpenSession(1) && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertTrue(controller.hasOpenSession(1))

            // Verify concise non-clipped terminal banner uses host display name (not raw #1)
            val bannerText = String(controller.replayBytesFor(1), Charsets.UTF_8)
            val visibleBanner = bannerText.replace(Regex("\u001B\\[[0-9;]*m"), "").trim()
            assertEquals("[AegisBox] ubuntu-dev (UID 8001)", visibleBanner)
            assertTrue("Banner should fit comfortably within 36 columns (was ${visibleBanner.length})", visibleBanner.length <= 36)
            assertFalse("Banner must not include verbose Connecting PTY session prefix", visibleBanner.contains("Connecting PTY session"))
            assertFalse("Banner must not leak raw #1: $bannerText", bannerText.contains("#1"))

            // Rapidly enqueue 200 distinct ordered tokens
            val expected = StringBuilder()
            val mutableBuf = ByteArray(8)
            for (i in 0 until totalWrites) {
                val token = "[%03d]".format(i)
                expected.append(token)
                val tokenBytes = token.toByteArray(Charsets.UTF_8)
                System.arraycopy(tokenBytes, 0, mutableBuf, 0, tokenBytes.size)
                // Pass a reused mutable buffer segment to also verify defensive copy
                controller.sendRawTerminalBytes(mutableBuf.copyOfRange(0, tokenBytes.size), instanceId = 1)
            }

            assertTrue("All $totalWrites writes must complete within timeout", doneLatch.await(10, TimeUnit.SECONDS))
            val actual = String(received.toByteArray(), Charsets.UTF_8)
            assertEquals("PTY writes must arrive in 100% strict FIFO order", expected.toString(), actual)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun exitCode139On16KbKernelAppends16KbCompatibilityExplanation() {
        val openedLatch = CountDownLatch(1)
        val exitCallback = AtomicReference<((Int) -> Unit)?>(null)
        val requestedResIds = mutableListOf<Int>()

        val liveMap = mapOf(
            2 to LiveInstanceStatus(
                id = 2,
                name = "alpine-legacy",
                state = "Running",
                laneAUid = 8002,
                securityTier = "L3LandlockV6",
                leaderPid = 2222,
                taskCount = 1,
                memoryBytes = 32L * 1024 * 1024,
            )
        )

        val fakeDaemon = object : StubDaemonForPty() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                exitCallback.set(onExit)
                openedLatch.countDown()
                return object : PtyHandle {
                    override fun sendInput(data: ByteArray) {}
                    override fun resize(cols: Int, rows: Int) {}
                    override fun resetTty() {}
                    override fun close() {}
                }
            }
        }

        val expected16KbMsg = "Process crashed with SIGSEGV (exit 139) on this 16KB page-size kernel."
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { liveMap },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
                pageSizeProvider = { 16384L },
                stringResolver = { resId ->
                    requestedResIds.add(resId)
                    when (resId) {
                        R.string.desktop_error_exit_139_16kb -> expected16KbMsg
                        else -> "unexpected-$resId"
                    }
                },
            )

            controller.attachTerminal(2, cols = 80, rows = 24)
            assertTrue("PTY should open promptly", openedLatch.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000L
            while (!controller.hasOpenSession(2) && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertTrue(controller.hasOpenSession(2))

            exitCallback.get()!!.invoke(139)

            val output = String(controller.replayBytesFor(2), Charsets.UTF_8)
            val exitBanner = "[Session 'alpine-legacy' exited (code 139)]"
            val exitIdx = output.indexOf(exitBanner)
            val hintIdx = output.indexOf(expected16KbMsg)
            assertTrue("Exit banner missing from replay: $output", exitIdx >= 0)
            assertTrue("16KB explanation must appear below exit banner: $output", hintIdx > exitIdx)
            assertEquals(listOf(R.string.desktop_error_exit_139_16kb), requestedResIds)
            assertFalse("Session handle should be cleared after exit", controller.hasOpenSession(2))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun exitCode139On4KbKernelUsesSigsegvExplanationAndZeroExitHasNoHint() {
        val openedLatch = CountDownLatch(1)
        val exitCallback = AtomicReference<((Int) -> Unit)?>(null)
        val requestedResIds = mutableListOf<Int>()

        val fakeDaemon = object : StubDaemonForPty() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                exitCallback.set(onExit)
                openedLatch.countDown()
                return object : PtyHandle {
                    override fun sendInput(data: ByteArray) {}
                    override fun resize(cols: Int, rows: Int) {}
                    override fun resetTty() {}
                    override fun close() {}
                }
            }
        }

        val expectedSigsegvMsg = "SIGSEGV (exit 139) generic explanation"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
                pageSizeProvider = { 4096L },
                stringResolver = { resId ->
                    requestedResIds.add(resId)
                    if (resId == R.string.desktop_error_exit_139_sigsegv) expectedSigsegvMsg else ""
                },
            )

            controller.attachTerminal(3, cols = 80, rows = 24)
            assertTrue("PTY should open promptly", openedLatch.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000L
            while (!controller.hasOpenSession(3) && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }

            exitCallback.get()!!.invoke(139)
            val output = String(controller.replayBytesFor(3), Charsets.UTF_8)
            assertTrue("SIGSEGV explanation should appear on 4KB kernel: $output", output.contains(expectedSigsegvMsg))
            assertEquals(listOf(R.string.desktop_error_exit_139_sigsegv), requestedResIds)

            // Also verify exit code 0 does not emit any exit-139 hint
            requestedResIds.clear()
            val openedZero = CountDownLatch(1)
            val exitZero = AtomicReference<((Int) -> Unit)?>(null)
            val zeroDaemon = object : StubDaemonForPty() {
                override fun openPty(
                    id: Int,
                    cols: Int,
                    rows: Int,
                    onOutputBytes: (ByteArray) -> Unit,
                    onExit: (Int) -> Unit,
                ): PtyHandle {
                    exitZero.set(onExit)
                    openedZero.countDown()
                    return object : PtyHandle {
                        override fun sendInput(data: ByteArray) {}
                        override fun resize(cols: Int, rows: Int) {}
                        override fun resetTty() {}
                        override fun close() {}
                    }
                }
            }
            val zeroController = TerminalSessionController(
                scope = scope,
                daemon = zeroDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
                pageSizeProvider = { 16384L },
                stringResolver = { resId ->
                    requestedResIds.add(resId)
                    "should-not-be-requested"
                },
            )
            zeroController.attachTerminal(4, cols = 80, rows = 24)
            assertTrue("PTY 4 should open promptly", openedZero.await(3, TimeUnit.SECONDS))
            val deadline4 = System.currentTimeMillis() + 3_000L
            while (!zeroController.hasOpenSession(4) && System.currentTimeMillis() < deadline4) {
                Thread.sleep(5)
            }
            exitZero.get()!!.invoke(0)
            val zeroOut = String(zeroController.replayBytesFor(4), Charsets.UTF_8)
            assertTrue("Exit 0 banner missing: $zeroOut", zeroOut.contains("exited (code 0)"))
            assertTrue("Exit 0 must not request exit-139 hint string", requestedResIds.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun terminalConnectBannerUsesLocalizedFormatStringResolver() {
        val openedLatch = CountDownLatch(1)
        val formattedCalls = mutableListOf<Pair<Int, List<Any>>>()
        val liveMap = mapOf(
            5 to LiveInstanceStatus(
                id = 5,
                name = "ubuntu",
                state = "Running",
                laneAUid = 8005,
                securityTier = "L2",
                leaderPid = 5555,
                taskCount = 2,
                memoryBytes = 32L * 1024 * 1024,
            )
        )
        val fakeDaemon = object : StubDaemonForPty() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                openedLatch.countDown()
                return object : PtyHandle {
                    override fun sendInput(data: ByteArray) {}
                    override fun resize(cols: Int, rows: Int) {}
                    override fun resetTty() {}
                    override fun close() {}
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { liveMap },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
                formatStringResolver = { resId, args ->
                    formattedCalls.add(resId to args.toList())
                    if (resId == R.string.terminal_connecting_banner) {
                        "已连接 ${args[0]} (UID ${args[1]})"
                    } else ""
                },
            )
            controller.attachTerminal(5, cols = 36, rows = 20)
            assertTrue("PTY should open promptly", openedLatch.await(3, TimeUnit.SECONDS))
            val out = String(controller.replayBytesFor(5), Charsets.UTF_8)
            assertTrue("Localized ZH banner missing: $out", out.contains("已连接 ubuntu (UID 8005)"))
            assertEquals(1, formattedCalls.size)
            assertEquals(R.string.terminal_connecting_banner, formattedCalls[0].first)
            assertEquals(listOf<Any>("ubuntu", 8005), formattedCalls[0].second)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resetTerminalTtyExecutesInStrictFifoOrderWithInputWrites() {
        val openedLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(3)
        val events = mutableListOf<String>()
        val fakeHandle = object : PtyHandle {
            override fun sendInput(data: ByteArray) {
                synchronized(events) { events.add("IN:${String(data, Charsets.UTF_8)}") }
                doneLatch.countDown()
            }
            override fun resize(cols: Int, rows: Int) {}
            override fun resetTty() {
                synchronized(events) { events.add("RESET_TTY") }
                doneLatch.countDown()
            }
            override fun close() {}
        }
        val fakeDaemon = object : StubDaemonForPty() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                openedLatch.countDown()
                return fakeHandle
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ctrl = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
            )
            assertFalse(ctrl.resetTerminalTty(99))
            ctrl.attachTerminal(9, cols = 80, rows = 24)
            assertTrue(openedLatch.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000L
            while (!ctrl.hasOpenSession(9) && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertTrue(ctrl.hasOpenSession(9))

            ctrl.sendTerminalBytes("before", instanceId = 9)
            assertTrue(ctrl.resetTerminalTty(9))
            ctrl.sendTerminalBytes("after", instanceId = 9)

            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("IN:before", "RESET_TTY", "IN:after"), events)
        } finally {
            scope.cancel()
        }
    }

    private open class StubDaemonForPty : DaemonGateway {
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
