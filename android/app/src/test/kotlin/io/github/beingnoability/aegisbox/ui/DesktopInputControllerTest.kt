package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopInputControllerTest {

    @Test
    fun sendAtomicChordReleasesModifiersInReverseOrderWithoutStuckKeys() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        var state = DesktopUiState(desktopWidth = 1984, desktopHeight = 892)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { 42L },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = {},
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, x, y -> events.add("MOVE:$x,$y") },
                sendPointerButtonFn = { _, b, p -> events.add("BTN:$b:$p") },
                sendKeyEventFn = { _, sym, p, _ -> events.add("KEY:0x${sym.toString(16)}:$p") },
                setClipboardFn = { _, _ -> true },
            )

            ctrl.sendAtomicChord(listOf(0xFFE3, 0xFFE1, 0xFFE3), 'c'.code)
            advanceUntilIdle()

            assertEquals(
                listOf(
                    "KEY:0xffe3:true",
                    "KEY:0xffe1:true",
                    "KEY:0x63:true",
                    "KEY:0x63:false",
                    "KEY:0xffe1:false",
                    "KEY:0xffe3:false",
                ),
                events,
            )
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun sendAtomicPointerClickAndScrollExecuteStrictlyInFifoOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        var state = DesktopUiState(desktopWidth = 1984, desktopHeight = 892)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { 42L },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = {},
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, x, y -> events.add("MOVE:$x,$y") },
                sendPointerButtonFn = { _, b, p -> events.add("BTN:$b:$p") },
                sendKeyEventFn = { _, sym, p, _ -> events.add("KEY:0x${sym.toString(16)}:$p") },
                setClipboardFn = { _, _ -> true },
            )

            ctrl.sendAtomicPointerClick(listOf(0xFFE3), 1)
            ctrl.sendAtomicScroll(listOf(0xFFE3), 4)
            advanceUntilIdle()

            assertEquals(
                listOf(
                    "KEY:0xffe3:true",
                    "BTN:1:true",
                    "BTN:1:false",
                    "KEY:0xffe3:false",
                    "KEY:0xffe3:true",
                    "BTN:4:true",
                    "BTN:4:false",
                    "KEY:0xffe3:false",
                ),
                events,
            )
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun sendPointerMoveExactAccumulatesSubPixelDeltasWithoutExtraMultiplier() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val moves = mutableListOf<Pair<Int, Int>>()
        var state = DesktopUiState(desktopWidth = 2480, desktopHeight = 1116, pointerX = 100, pointerY = 200)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { 42L },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = {},
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, x, y -> moves.add(x to y) },
                sendPointerButtonFn = { _, _, _ -> },
                sendKeyEventFn = { _, _, _, _ -> },
                setClipboardFn = { _, _ -> true },
            )

            // Two 0.6px slow trackpad ticks accumulate to +1px (exact, no 1.4x inflation!)
            ctrl.sendPointerMoveExact(0.6f, 0.0f)
            ctrl.sendPointerMoveExact(0.6f, 0.0f)
            ctrl.sendPointerMoveExact(10.0f, -5.0f)
            runCurrent()
            advanceUntilIdle()

            assertEquals(111, state.pointerX)
            assertEquals(195, state.pointerY)
            assertEquals(listOf(101 to 200, 111 to 195), moves)
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun pasteClipboardToDesktopRecordsManualPasteBeforeX11WriteAndTriggersShiftInsert() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        val banners = mutableListOf<UiText>()
        var state = DesktopUiState(desktopWidth = 1984, desktopHeight = 892)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { 42L },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = { banners.add(it) },
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, _, _ -> },
                sendPointerButtonFn = { _, _, _ -> },
                sendKeyEventFn = { _, sym, p, _ -> events.add("KEY:0x${sym.toString(16)}:$p") },
                setClipboardFn = { _, text ->
                    events.add("CLIP:$text")
                    true
                },
                onManualPasteRecorded = { text -> events.add("RECORD:$text") },
            )

            ctrl.pasteClipboardToDesktop("secret-pass")
            advanceUntilIdle()

            assertEquals(
                listOf(
                    "RECORD:secret-pass",
                    "CLIP:secret-pass",
                    "KEY:0xffe1:true",
                    "KEY:0xff63:true",
                    "KEY:0xff63:false",
                    "KEY:0xffe1:false",
                ),
                events,
            )
            assertEquals(listOf(UiText.Res(R.string.desktop_clipboard_pasted)), banners)
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun pasteClipboardToDesktopSkipsCallbackOnBlankDetachedOrOversizedAndHandlesWriteFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        val banners = mutableListOf<UiText>()
        var handle = 0L
        var clipResult = false
        var state = DesktopUiState(desktopWidth = 1984, desktopHeight = 892)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { handle },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = { banners.add(it) },
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, _, _ -> },
                sendPointerButtonFn = { _, _, _ -> },
                sendKeyEventFn = { _, sym, p, _ -> events.add("KEY:0x${sym.toString(16)}:$p") },
                setClipboardFn = { _, text ->
                    events.add("CLIP:$text")
                    clipResult
                },
                onManualPasteRecorded = { text -> events.add("RECORD:$text") },
            )

            // Blank text
            ctrl.pasteClipboardToDesktop("   ")
            // Detached handle (0L)
            ctrl.pasteClipboardToDesktop("valid")
            // Attached, oversized (> 256 KiB)
            handle = 42L
            ctrl.pasteClipboardToDesktop("a".repeat(NativeDisplayBridge.MAX_CLIPBOARD_BYTES + 1))
            advanceUntilIdle()

            assertEquals(emptyList<String>(), events)
            assertEquals(
                listOf(
                    UiText.Res(R.string.desktop_clipboard_empty),
                    UiText.Res(R.string.desktop_clipboard_failed),
                    UiText.Res(R.string.desktop_clipboard_failed),
                ),
                banners,
            )

            // Attached, normal size, but native write fails -> stops before Shift+Insert
            banners.clear()
            ctrl.pasteClipboardToDesktop("retry-me")
            advanceUntilIdle()

            assertEquals(listOf("RECORD:retry-me", "CLIP:retry-me"), events)
            assertEquals(listOf(UiText.Res(R.string.desktop_clipboard_failed)), banners)
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun enqueueClipboardSyncStateSerializesInFifoOrderWithLiveSupplierEvaluation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        var handle = 0L
        var active = false
        var state = DesktopUiState(desktopWidth = 1984, desktopHeight = 892)

        try {
            val ctrl = DesktopInputController(
                scope = ctrlScope,
                displayHandleProvider = { handle },
                desktopStateProvider = { state },
                updateDesktop = { state = it(state) },
                onStatusBanner = {},
                desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, _, _ -> },
                sendPointerButtonFn = { _, _, _ -> },
                sendKeyEventFn = { _, _, _, _ -> },
                setClipboardFn = { _, text ->
                    events.add("CLIP:$text")
                    true
                },
                setClipboardSyncFn = { _, en ->
                    events.add("SYNC:$en")
                    true
                },
            )

            // Detached handle skips dispatch cleanly
            active = true
            ctrl.enqueueClipboardSyncState { active }
            advanceUntilIdle()
            assertEquals(emptyList<String>(), events)

            // Rapid true -> false flip before queue drains evaluates live supplier -> stale true never overrides false
            handle = 42L
            active = true
            ctrl.enqueueClipboardSyncState { active }
            active = false
            ctrl.enqueueClipboardSyncState { active }
            advanceUntilIdle()
            assertEquals(listOf("SYNC:false", "SYNC:false"), events)

            // Interleaved sync toggles and clipboard writes execute strictly in FIFO order
            events.clear()
            active = true
            ctrl.enqueueClipboardSyncState { active }
            runCurrent()
            ctrl.syncDesktopClipboard("hello")
            runCurrent()
            active = false
            ctrl.enqueueClipboardSyncState { active }
            advanceUntilIdle()
            assertEquals(listOf("SYNC:true", "CLIP:hello", "SYNC:false"), events)
        } finally {
            ctrlScope.cancel()
        }
    }
}
