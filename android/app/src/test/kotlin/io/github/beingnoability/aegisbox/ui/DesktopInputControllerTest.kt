package io.github.beingnoability.aegisbox.ui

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
}
