package com.aegisbox.app.ui

import com.aegisbox.app.core.BackupManifestDto
import com.aegisbox.app.core.DaemonExecResult
import com.aegisbox.app.core.DaemonGateway
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.LivePodStatus
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.PtyHandle
import com.aegisbox.app.core.VaultStore
import com.aegisbox.app.ui.oci.isValidOciVolumeName
import com.aegisbox.app.ui.workspace.DesktopResolution
import com.aegisbox.app.ui.workspace.DesktopResolutionPolicy
import com.aegisbox.app.ui.workspace.DesktopResolutionPreset
import com.aegisbox.app.ui.workspace.TerminalExtraKey
import com.aegisbox.app.ui.workspace.TerminalKeyEncoder
import com.aegisbox.app.ui.workspace.TerminalModifierState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Phase3WorkstationUnitTest {

    /* ==================== TerminalKeyEncoder Tests ==================== */

    @Test
    fun extraKeysEmitExactVt100XtermSequences() {
        assertArrayEquals(byteArrayOf(0x1B), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.ESC).bytes)
        assertArrayEquals(byteArrayOf(0x09), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.TAB).bytes)
        assertArrayEquals("\u001B[A".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.UP).bytes)
        assertArrayEquals("\u001B[B".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.DOWN).bytes)
        assertArrayEquals("\u001B[D".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.LEFT).bytes)
        assertArrayEquals("\u001B[C".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.RIGHT).bytes)
        assertArrayEquals("\u001B[H".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.HOME).bytes)
        assertArrayEquals("\u001B[F".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.END).bytes)
        assertArrayEquals("\u001B[5~".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.PGUP).bytes)
        assertArrayEquals("\u001B[6~".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.PGDN).bytes)
        assertArrayEquals("/".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.SLASH).bytes)
        assertArrayEquals("-".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.MINUS).bytes)
        assertArrayEquals("|".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.PIPE).bytes)
        assertArrayEquals("~".toByteArray(), TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.TILDE).bytes)
    }

    @Test
    fun stickyCtrlModulatesLettersAndResetsModifiers() {
        val ctrl = TerminalModifierState(ctrl = true)
        val ctrlC = TerminalKeyEncoder.encodeChar('c', ctrl)
        assertArrayEquals(byteArrayOf(0x03), ctrlC.bytes)
        assertEquals(TerminalModifierState(), ctrlC.nextModifiers)

        val ctrlD = TerminalKeyEncoder.encodeChar('D', ctrl)
        assertArrayEquals(byteArrayOf(0x04), ctrlD.bytes)
        assertFalse(ctrlD.nextModifiers.hasAny)

        val ctrlL = TerminalKeyEncoder.encodeChar('l', ctrl)
        assertArrayEquals(byteArrayOf(0x0C), ctrlL.bytes)

        val ctrlZ = TerminalKeyEncoder.encodeChar('z', ctrl)
        assertArrayEquals(byteArrayOf(0x1A), ctrlZ.bytes)

        // Full A..Z range maps to 0x01..0x1A
        for (i in 0 until 26) {
            val lower = ('a'.code + i).toChar()
            val upper = ('A'.code + i).toChar()
            val expected = byteArrayOf((i + 1).toByte())
            assertArrayEquals(expected, TerminalKeyEncoder.encodeChar(lower, ctrl).bytes)
            assertArrayEquals(expected, TerminalKeyEncoder.encodeChar(upper, ctrl).bytes)
        }
    }

    @Test
    fun stickyAltPrefixesEscAndResetsModifiers() {
        val alt = TerminalModifierState(alt = true)
        val altX = TerminalKeyEncoder.encodeChar('x', alt)
        assertArrayEquals(byteArrayOf(0x1B, 'x'.code.toByte()), altX.bytes)
        assertEquals(TerminalModifierState(), altX.nextModifiers)

        val ctrlAltC = TerminalKeyEncoder.encodeChar('c', TerminalModifierState(ctrl = true, alt = true))
        assertArrayEquals(byteArrayOf(0x1B, 0x03), ctrlAltC.bytes)
        assertFalse(ctrlAltC.nextModifiers.hasAny)

        val ctrlLeft = TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.LEFT, TerminalModifierState(ctrl = true))
        assertArrayEquals("\u001B[1;5D".toByteArray(), ctrlLeft.bytes)
        assertFalse(ctrlLeft.nextModifiers.hasAny)

        val altRight = TerminalKeyEncoder.encodeExtraKey(TerminalExtraKey.RIGHT, alt)
        assertArrayEquals("\u001B[1;3C".toByteArray(), altRight.bytes)
        assertFalse(altRight.nextModifiers.hasAny)
    }

    @Test
    fun emptyInputPreservesActiveStickyModifiers() {
        val sticky = TerminalModifierState(ctrl = true, alt = false)
        val res = TerminalKeyEncoder.encodeInputBytes(ByteArray(0), sticky)
        assertEquals(0, res.bytes.size)
        assertEquals(sticky, res.nextModifiers)
    }

    /* ==================== DesktopResolutionPolicy Tests ==================== */

    @Test
    fun autoFitProducesEvenClampedAspectPreservingSizes() {
        val cases = listOf(
            // Portrait phones
            1080 to 2400,
            720 to 1280,
            360 to 640,
            1117 to 2481,
            // Landscape phones, tablets & 4K monitors
            2480 to 1116,
            1920 to 1080,
            2560 to 1600,
            3840 to 2160,
            1365 to 767,
            500 to 300,
        )
        for ((vw, vh) in cases) {
            val res = DesktopResolutionPolicy.computeAdaptiveSize(vw, vh, DesktopResolutionPreset.AUTO_FIT)
            assertTrue("Width ${res.width} out of bounds for ${vw}x${vh}", res.width in DesktopResolutionPolicy.MIN_WIDTH..DesktopResolutionPolicy.MAX_WIDTH)
            assertTrue("Height ${res.height} out of bounds for ${vw}x${vh}", res.height in DesktopResolutionPolicy.MIN_HEIGHT..DesktopResolutionPolicy.MAX_HEIGHT)
            assertEquals("Width must be even for ${vw}x${vh}", 0, res.width % 2)
            assertEquals("Height must be even for ${vw}x${vh}", 0, res.height % 2)
            if (vw > vh) {
                assertTrue("Landscape input ${vw}x${vh} should stay landscape (got ${res.width}x${res.height})", res.width >= res.height)
            } else if (vh > vw) {
                assertTrue("Portrait input ${vw}x${vh} should stay portrait (got ${res.width}x${res.height})", res.height >= res.width)
            }
        }
        assertEquals(DesktopResolution(1920, 1080), DesktopResolutionPolicy.computeAdaptiveSize(3840, 2160))
        assertEquals(DesktopResolution(1920, 1200), DesktopResolutionPolicy.computeAdaptiveSize(2560, 1600))
        assertEquals(DesktopResolution(1280, 720), DesktopResolutionPolicy.computeAdaptiveSize(0, 0))
    }

    @Test
    fun discretePresetsReturnExactStandardDimensions() {
        assertEquals(DesktopResolution(1280, 720), DesktopResolutionPolicy.computeAdaptiveSize(1080, 2400, DesktopResolutionPreset.HD_720P))
        assertEquals(DesktopResolution(1600, 900), DesktopResolutionPolicy.computeAdaptiveSize(1080, 2400, DesktopResolutionPreset.HD_900P))
        assertEquals(DesktopResolution(1920, 1080), DesktopResolutionPolicy.computeAdaptiveSize(720, 1280, DesktopResolutionPreset.FHD_1080P))
        assertEquals(DesktopResolutionPreset.HD_900P, DesktopResolutionPreset.fromId("900p"))
        assertEquals(DesktopResolutionPreset.AUTO_FIT, DesktopResolutionPreset.fromId("unknown"))
    }

    @Test
    fun ignoresTransientImeHeightDeltasButReconfiguresOnGenuineOrientationFlip() {
        // Portrait IME opening (normal and tall IME shrinking height below width!)
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1080, prevViewH = 2200,
                newViewW = 1080, newViewH = 1300,
                preset = DesktopResolutionPreset.AUTO_FIT,
            ),
        )
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1080, prevViewH = 2200,
                newViewW = 1080, newViewH = 850,
                preset = DesktopResolutionPreset.AUTO_FIT,
            ),
        )
        // Landscape IME opening
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 2400, prevViewH = 1080,
                newViewW = 2400, newViewH = 520,
                preset = DesktopResolutionPreset.AUTO_FIT,
            ),
        )
        // Genuine portrait -> landscape orientation flip MUST reconfigure
        assertTrue(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1080, prevViewH = 2400,
                newViewW = 2400, newViewH = 1080,
                preset = DesktopResolutionPreset.AUTO_FIT,
            ),
        )
        // Discrete presets NEVER reconfigure on viewport resize
        assertFalse(
            DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = 1080, prevViewH = 2400,
                newViewW = 2400, newViewH = 1080,
                preset = DesktopResolutionPreset.HD_720P,
            ),
        )
    }

    /* ==================== Multi-Session PTY & Progress Parsing Tests ==================== */

    @Test
    fun ociPullProgressParsesLayerFractionsMonotonically() {
        val p0 = OciController.parseOciPullProgress("Resolving nginx:alpine (arm64) via Docker Hub...", null)
        val p1 = OciController.parseOciPullProgress("Selected linux/arm64 manifest (sha256:1234)...", p0)
        val p2 = OciController.parseOciPullProgress("Pulling config: 50% (0.1 MB)", p1)
        val p3 = OciController.parseOciPullProgress("Pulling layer 1/4: 50% (2.0 MB)", p2)
        val p4 = OciController.parseOciPullProgress("Cache hit for layer 2/4 (abcdef123456)", p3)
        val p5 = OciController.parseOciPullProgress("Pulling layer 4/4: 100% (10.0 MB)", p4)
        val p6 = OciController.parseOciPullProgress("Pulled nginx:alpine (4 layers, 12 MB cached)", p5)
        assertNotNull(p0)
        assertTrue(p0!! < p1!! && p1 < p2!! && p2 < p3!! && p3 < p4!! && p4 < p5!! && p5 < p6!!)
        assertEquals(1.0f, p6!!, 0.001f)
    }

    @Test
    fun terminalSessionControllerSupportsMultiTabSwitchingReplayAndResize() {
        val handles = ConcurrentHashMap<Int, FakePtyHandle>()
        val openedLatch = CountDownLatch(2)
        val fakeDaemon = object : MinimalStubDaemon() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                val h = FakePtyHandle(id, onOutputBytes)
                handles[id] = h
                onOutputBytes("\u001B[32mhost#$id\$ \u001B[0m".toByteArray())
                openedLatch.countDown()
                return h
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var activeReported: Int? = null
            val ctrl = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = { activeReported = it },
            )

            ctrl.attachTerminal(1, cols = 80, rows = 24)
            ctrl.attachTerminal(101, cols = 90, rows = 30)
            assertTrue(openedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(1, 101), ctrl.sessions.value)
            assertEquals(101, activeReported)

            // Switching back to session 1 keeps session 101 alive and replays unmodified ANSI bytes
            ctrl.attachTerminal(1)
            assertEquals(1, activeReported)
            assertTrue(ctrl.hasOpenSession(101))
            val replay1 = String(ctrl.replayBytesFor(1), Charsets.UTF_8)
            assertTrue("Raw ANSI escape sequence must be preserved verbatim!", replay1.contains("\u001B[32mhost#1$ \u001B[0m"))

            // Resize routes directly to specific session handle
            ctrl.resizeTerminal(101, cols = 120, rows = 40)
            Thread.sleep(60)
            assertEquals(120 to 40, handles[101]?.lastResize)

            // Closing one session falls back cleanly to the remaining session
            ctrl.closePty(1)
            assertEquals(listOf(101), ctrl.sessions.value)
            assertEquals(101, activeReported)
            assertTrue(handles[1]?.closed == true)
            assertFalse(handles[101]?.closed == true)

            ctrl.closeAllPtys()
            assertTrue(ctrl.sessions.value.isEmpty())
            assertTrue(handles[101]?.closed == true)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun terminalSessionReplaySnapshotWithSeqDeduplicatesWithoutDropsOrDuplicates() {
        val handles = ConcurrentHashMap<Int, FakePtyHandle>()
        val openedLatch = CountDownLatch(1)
        val fakeDaemon = object : MinimalStubDaemon() {
            override fun openPty(
                id: Int,
                cols: Int,
                rows: Int,
                onOutputBytes: (ByteArray) -> Unit,
                onExit: (Int) -> Unit,
            ): PtyHandle {
                val h = FakePtyHandle(id, onOutputBytes)
                handles[id] = h
                onOutputBytes("PROMPT-INIT> ".toByteArray())
                openedLatch.countDown()
                return h
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val ctrl = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {},
            )

            ctrl.attachTerminal(7, cols = 80, rows = 24)
            assertTrue(openedLatch.await(3, TimeUnit.SECONDS))
            val handle = handles[7]!!

            // Verify seq increases monotonically across emissions
            val (seq1, snap1) = ctrl.replaySnapshotWithSeq(7)
            assertTrue("Initial snapshot seq must be > 0", seq1 > 0L)
            assertTrue(String(snap1, Charsets.UTF_8).contains("PROMPT-INIT> "))

            handle.onOutput("PRE-SUB-CHUNK\r\n".toByteArray())
            val (seq2, _) = ctrl.replaySnapshotWithSeq(7)
            assertTrue("seq must increase monotonically ($seq2 > $seq1)", seq2 > seq1)

            // Subscribe using exact TermlibTerminalPane onSubscription + seq > maxReplayedSeq protocol
            val delivered = Collections.synchronizedList(mutableListOf<String>())
            val liveSeqs = Collections.synchronizedList(mutableListOf<Long>())
            val liveLatch = CountDownLatch(2)
            val collectorJob = scope.launch {
                var maxReplayedSeq = 0L
                ctrl.terminalChunks
                    .onSubscription {
                        val (replayedSeq, snap) = ctrl.replaySnapshotWithSeq(7)
                        maxReplayedSeq = replayedSeq
                        if (snap.isNotEmpty()) delivered.add(String(snap, Charsets.UTF_8))
                        // Emit immediately after snapshot while already subscribed
                        handle.onOutput("LIVE-1\r\n".toByteArray())
                    }
                    .collect { chunk ->
                        if (chunk.instanceId == 7 && chunk.seq > maxReplayedSeq) {
                            liveSeqs.add(chunk.seq)
                            delivered.add(String(chunk.bytes, Charsets.UTF_8))
                            liveLatch.countDown()
                        }
                    }
            }

            handle.onOutput("LIVE-2\r\n".toByteArray())
            assertTrue(liveLatch.await(3, TimeUnit.SECONDS))
            collectorJob.cancel()

            val fullStream = delivered.joinToString("")
            fun countOccurrences(needle: String): Int =
                fullStream.windowed(needle.length).count { it == needle }

            assertEquals("Initial prompt must appear exactly once", 1, countOccurrences("PROMPT-INIT> "))
            assertEquals("Pre-sub chunk must appear exactly once", 1, countOccurrences("PRE-SUB-CHUNK\r\n"))
            assertEquals("LIVE-1 must appear exactly once", 1, countOccurrences("LIVE-1\r\n"))
            assertEquals("LIVE-2 must appear exactly once", 1, countOccurrences("LIVE-2\r\n"))
            assertEquals("Expected 2 live chunks", 2, liveSeqs.size)
            assertTrue("Live chunk seqs must be strictly monotonic", liveSeqs[0] > seq2 && liveSeqs[1] > liveSeqs[0])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun uiStateWithBannerBumpsEventIdAndClearsBusyFieldsCleanly() {
        val busyState = AegisUiState().withBusy(
            label = "Pulling nginx:alpine...",
            progress = 0.65f,
            canCancel = true,
        )
        assertTrue(busyState.busy)
        assertEquals(0.65f, busyState.busyProgress!!, 0.001f)
        assertEquals("Pulling nginx:alpine...", busyState.busyLabel)
        assertTrue(busyState.canCancelBusy)
        assertEquals(0L, busyState.statusEventId)

        val doneState = busyState.withBanner("Pulled nginx:alpine", busy = false)
        assertEquals(1L, doneState.statusEventId)
        assertEquals("Pulled nginx:alpine", doneState.statusBanner)
        assertFalse(doneState.busy)
        assertNull(doneState.busyProgress)
        assertEquals("", doneState.busyLabel)
        assertFalse(doneState.canCancelBusy)

        val nextErrState = doneState.withBanner("Start failed: boom", busy = false)
        assertEquals(2L, nextErrState.statusEventId)
        assertEquals("Start failed: boom", nextErrState.statusBanner)
    }

    @Test
    fun createVolumeNameValidatorRejectsInvalidAndAcceptsValidNames() {
        // Valid names
        assertTrue(isValidOciVolumeName("pg_data-1.vol"))
        assertTrue(isValidOciVolumeName("a"))
        assertTrue(isValidOciVolumeName("0data"))
        assertTrue(isValidOciVolumeName("a".repeat(64)))
        assertTrue(isValidOciVolumeName("  valid_name-2.0  "))

        // Invalid names
        assertFalse(isValidOciVolumeName(""))
        assertFalse(isValidOciVolumeName("   "))
        assertFalse(isValidOciVolumeName("../evil"))
        assertFalse(isValidOciVolumeName(".hidden"))
        assertFalse(isValidOciVolumeName("-dashstart"))
        assertFalse(isValidOciVolumeName("_underscore"))
        assertFalse(isValidOciVolumeName("bad/slash"))
        assertFalse(isValidOciVolumeName("has space"))
        assertFalse(isValidOciVolumeName("a".repeat(65)))
    }

    private class FakePtyHandle(
        val id: Int,
        val onOutput: (ByteArray) -> Unit,
    ) : PtyHandle {
        @Volatile var lastResize: Pair<Int, Int>? = null
        @Volatile var closed: Boolean = false
        override fun sendInput(data: ByteArray) {}
        override fun resize(cols: Int, rows: Int) { lastResize = cols to rows }
        override fun close() { closed = true }
    }

    private open class MinimalStubDaemon : DaemonGateway {
        override val isConnected: Boolean = true
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun listInstances(): List<LiveInstanceStatus> = emptyList()
        override fun formatExt4(imagePath: String, label: String) {}
        override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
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
        override fun trimInstance(id: Int): String = ""
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult = DaemonExecResult(0, "", "")
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
        override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
        override fun formatVolume(volumeName: String, volumeImagePath: String) {}
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?) {}
        override fun createPod(podId: String, name: String, dnsPort: Int, proxyUrl: String?, netRelaySockPath: String?, netRelayToken: String?): LivePodStatus = throw UnsupportedOperationException()
        override fun stopPod(podId: String) {}
        override fun listPods(): List<LivePodStatus> = emptyList()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
