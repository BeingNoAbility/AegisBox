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
import io.github.beingnoability.aegisbox.core.ProgressEvent
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.oci.isValidOciVolumeName
import io.github.beingnoability.aegisbox.ui.workspace.AEGIS_ANSI_16_PALETTE
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolution
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPreset
import io.github.beingnoability.aegisbox.ui.workspace.STUDIO_TERM_BG_ARGB
import io.github.beingnoability.aegisbox.ui.workspace.STUDIO_TERM_FG_ARGB
import io.github.beingnoability.aegisbox.ui.workspace.TerminalExtraKey
import io.github.beingnoability.aegisbox.ui.workspace.TerminalKeyEncoder
import io.github.beingnoability.aegisbox.ui.workspace.TerminalModifierState
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
    fun progressEventsMapToLocalizedUiTextAndMonotonicFractions() {
        val (t0, p0) = UiMessageMapper.mapProgress(ProgressEvent.ResolvingImage("nginx:alpine", "arm64", "Docker Hub"), null)
        val (t1, p1) = UiMessageMapper.mapProgress(ProgressEvent.SelectedManifest("arm64", "sha256:1234"), p0)
        val (t2, p2) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingConfig(50, 0.1), p1)
        val (t3, p3) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingLayer(1, 4, 50, 2.0), p2)
        val (t4, p4) = UiMessageMapper.mapProgress(ProgressEvent.LayerCacheHit(2, 4), p3)
        val (t5, p5) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingLayer(4, 4, 100, 10.0), p4)
        val (t6, p6) = UiMessageMapper.mapProgress(ProgressEvent.PulledImage("nginx:alpine", 4, 12L), p5)
        assertTrue(t0 is UiText.Res && t1 is UiText.Res && t2 is UiText.Res && t3 is UiText.Res && t4 is UiText.Res && t5 is UiText.Res && t6 is UiText.Res)
        assertNotNull(p0)
        assertTrue(p0!! < p1!! && p1 < p2!! && p2 < p3!! && p3 < p4!! && p4 < p5!! && p5 < p6!!)
        assertEquals(1.0f, p6!!, 0.001f)

        val (d1, dp1) = UiMessageMapper.mapProgress(ProgressEvent.DownloadingDistro("Ubuntu 24.04", 50, 15.0, 30.0))
        val (d2, dp2) = UiMessageMapper.mapProgress(ProgressEvent.VerifyingDistro("Ubuntu 24.04", 30L))
        assertTrue(d1 is UiText.Res && d2 is UiText.Res && dp1!! < dp2!!)

        val (c1, cp1) = UiMessageMapper.mapProgress(ProgressEvent.ValidatingCompose)
        val (c2, cp2) = UiMessageMapper.mapProgress(ProgressEvent.DeployingService("web", 1, 2, starting = false))
        val (c3, cp3) = UiMessageMapper.mapProgress(ProgressEvent.DeployingService("web", 1, 2, starting = true))
        assertTrue(c1 is UiText.Res && c2 is UiText.Res && c3 is UiText.Res && cp1!! < cp2!! && cp2 < cp3!!)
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
            val activeReportedRef = java.util.concurrent.atomic.AtomicReference<Int?>(null)
            val active1Latch = CountDownLatch(1)
            val active101Latch = CountDownLatch(1)
            val ctrl = TerminalSessionController(
                scope = scope,
                daemon = fakeDaemon,
                liveStatusesProvider = { emptyMap() },
                onOpenWorkspaceTerminal = {},
                onActiveSessionChanged = {
                    activeReportedRef.set(it)
                    if (it == 1) active1Latch.countDown()
                    if (it == 101) active101Latch.countDown()
                },
            )

            ctrl.attachTerminal(1, cols = 80, rows = 24)
            assertTrue(active1Latch.await(3, TimeUnit.SECONDS))
            ctrl.attachTerminal(101, cols = 90, rows = 30)
            assertTrue(openedLatch.await(3, TimeUnit.SECONDS))
            assertTrue(active101Latch.await(3, TimeUnit.SECONDS))
            // Wait for openPty() return value to be stored into ptySessions map on Dispatchers.IO
            val openDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((!ctrl.hasOpenSession(1) || !ctrl.hasOpenSession(101)) && System.nanoTime() < openDeadline) {
                Thread.sleep(5)
            }
            assertEquals(listOf(1, 101), ctrl.sessions.value)
            assertEquals(101, activeReportedRef.get())

            // Switching back to session 1 keeps session 101 alive and replays unmodified ANSI bytes
            ctrl.attachTerminal(1)
            assertEquals(1, activeReportedRef.get())
            assertTrue(ctrl.hasOpenSession(101))
            val replay1 = String(ctrl.replayBytesFor(1), Charsets.UTF_8)
            assertTrue("Raw ANSI escape sequence must be preserved verbatim!", replay1.contains("\u001B[32mhost#1$ \u001B[0m"))

            // Resize routes directly to specific session handle
            ctrl.resizeTerminal(101, cols = 120, rows = 40)
            val resizeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (handles[101]?.lastResize != (120 to 40) && System.nanoTime() < resizeDeadline) {
                Thread.sleep(5)
            }
            assertEquals(120 to 40, handles[101]?.lastResize)

            // Closing one session falls back cleanly to the remaining session
            ctrl.closePty(1)
            assertEquals(listOf(101), ctrl.sessions.value)
            assertEquals(101, activeReportedRef.get())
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
        val pullLabel = UiText.Res(R.string.msg_oci_pull_starting, "nginx:alpine")
        val busyState = AegisUiState().withBusy(
            label = pullLabel,
            progress = 0.65f,
            canCancel = true,
        )
        assertTrue(busyState.busy)
        assertEquals(0.65f, busyState.busyProgress!!, 0.001f)
        assertEquals(pullLabel, busyState.busyLabel)
        assertTrue(busyState.canCancelBusy)
        assertEquals(0L, busyState.statusEventId)

        val doneMsg = UiText.Res(R.string.msg_oci_pull_done, "nginx:alpine", 2, "arm64")
        val doneState = busyState.withBanner(doneMsg, busy = false)
        assertEquals(1L, doneState.statusEventId)
        assertEquals(doneMsg, doneState.statusBanner)
        assertFalse(doneState.busy)
        assertNull(doneState.busyProgress)
        assertNull(doneState.busyLabel)
        assertFalse(doneState.canCancelBusy)

        val errMsg = UiText.Res(R.string.msg_instance_start_failed, "boom")
        val nextErrState = doneState.withBanner(errMsg, busy = false)
        assertEquals(2L, nextErrState.statusEventId)
        assertEquals(errMsg, nextErrState.statusBanner)
        assertTrue(errMsg.isNotBlank())
        assertFalse(UiText.Dynamic("   ").isNotBlank())

        // consumeStatusBanner clears statusBanner ONLY for matching eventId while preserving statusEventId
        val staleConsume = nextErrState.consumeStatusBanner(1L)
        assertEquals(2L, staleConsume.statusEventId)
        assertEquals(errMsg, staleConsume.statusBanner)

        val consumed = nextErrState.consumeStatusBanner(2L)
        assertEquals(2L, consumed.statusEventId)
        assertNull(consumed.statusBanner)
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

    /* ==================== Phase U3 Desktop Pre-Warm & Studio ANSI-16 Tests ==================== */

    @Test
    fun desktopBootPhaseProgressIsStrictlyMonotonicAndFpsOverlayDefaultsOff() {
        val ordered = listOf(
            DesktopBootPhase.IDLE,
            DesktopBootPhase.CONNECTING_DISPLAY,
            DesktopBootPhase.CHECKING_ENV,
            DesktopBootPhase.INSTALLING_DESKTOP,
            DesktopBootPhase.STARTING_DESKTOP,
            DesktopBootPhase.READY,
        )
        assertEquals(0f, DesktopBootPhase.IDLE.progress, 0.0001f)
        assertEquals(1f, DesktopBootPhase.READY.progress, 0.0001f)
        assertEquals(0f, DesktopBootPhase.FAILED.progress, 0.0001f)
        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "Expected ${ordered[i]} (${ordered[i].progress}) < ${ordered[i + 1]} (${ordered[i + 1].progress})",
                ordered[i].progress < ordered[i + 1].progress,
            )
        }

        val defaults = DesktopUiState()
        assertFalse("FPS overlay pill must default OFF in Calm Precision", defaults.showFpsOverlay)
        assertEquals(DesktopBootPhase.IDLE, defaults.desktopBootPhase)
        assertNull(defaults.desktopBootError)
    }

    @Test
    fun studioAnsi16PaletteMaintainsCleanContrastOnMatteCanvas() {
        fun linearize(byteVal: Int): Double {
            val c = byteVal / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        fun luminance(argb: Int): Double {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)
        }
        fun contrast(fg: Int, bg: Int): Double {
            val l1 = luminance(fg)
            val l2 = luminance(bg)
            return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
        }

        assertEquals(16, AEGIS_ANSI_16_PALETTE.size)
        assertEquals(0xFF101215.toInt(), STUDIO_TERM_BG_ARGB)
        assertEquals(0xFFE5E7EB.toInt(), STUDIO_TERM_FG_ARGB)

        val fgRatio = contrast(STUDIO_TERM_FG_ARGB, STUDIO_TERM_BG_ARGB)
        assertTrue("Default terminal fg contrast %.2f:1 must be >= 14.0:1".format(fgRatio), fgRatio >= 14.0)

        // Normal colors 1..7 and Bright colors 9..15 must clear WCAG 2.1 AA (>= 4.5:1) on #101215
        for (idx in (1..7) + (9..15)) {
            val ratio = contrast(AEGIS_ANSI_16_PALETTE[idx], STUDIO_TERM_BG_ARGB)
            assertTrue(
                "Studio ANSI[$idx] (#%06X) contrast %.2f:1 failed >= 4.5:1 on #101215".format(
                    AEGIS_ANSI_16_PALETTE[idx] and 0xFFFFFF,
                    ratio,
                ),
                ratio >= 4.5,
            )
        }
        // Bright Black (index 8, comments/dimmed UI) must maintain >= 3.0:1 readability
        val dimRatio = contrast(AEGIS_ANSI_16_PALETTE[8], STUDIO_TERM_BG_ARGB)
        assertTrue("Studio ANSI[8] contrast %.2f:1 must be >= 3.0:1".format(dimRatio), dimRatio >= 3.0)
    }

    private class FakePtyHandle(
        val id: Int,
        val onOutput: (ByteArray) -> Unit,
    ) : PtyHandle {
        @Volatile var lastResize: Pair<Int, Int>? = null
        @Volatile var closed: Boolean = false
        override fun sendInput(data: ByteArray) {}
        override fun resize(cols: Int, rows: Int) { lastResize = cols to rows }
        override fun resetTty() {}
        override fun close() { closed = true }
    }

    private open class MinimalStubDaemon : DaemonGateway {
        override val isConnected: Boolean = true
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun listInstances(): List<LiveInstanceStatus> = emptyList()
        override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {}
        override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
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
        override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
        override fun formatVolume(volumeName: String, volumeImagePath: String) {}
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?, timezone: String?, tzPosix: String?) {}
        override fun createPod(podId: String, name: String, dnsPort: Int, proxyUrl: String?, netRelaySockPath: String?, netRelayToken: String?): LivePodStatus = throw UnsupportedOperationException()
        override fun stopPod(podId: String) {}
        override fun listPods(): List<LivePodStatus> = emptyList()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
