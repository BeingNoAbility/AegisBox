package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.DaemonWireBuilder
import io.github.beingnoability.aegisbox.core.ExternalInputDeviceDto
import io.github.beingnoability.aegisbox.core.ExternalInputStatusDto
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalInputControllerTest {

    private val usbKeyboard = ExternalInputDeviceDto(
        path = "/dev/input/event4", name = "Keychron K2", bus = "usb",
        vendorId = 0x05ac, productId = 0x024f, isKeyboard = true, isMouse = false,
    )
    private val btMouse = ExternalInputDeviceDto(
        path = "/dev/input/event5", name = "MX Master 3S", bus = "bluetooth",
        vendorId = 0x046d, productId = 0xb034, isKeyboard = false, isMouse = true,
    )

    private class FakeRpcState(var devices: List<ExternalInputDeviceDto>) {
        var active = false
        var instanceId: Int? = null
        var grabEpoch = 0L
        var releasedByHotkey = false
        var listCalls = 0
        val grabCalls = mutableListOf<Pair<Int, Boolean>>()

        fun snapshot(): ExternalInputStatusDto {
            val grabbed = devices.map { it.copy(grabbed = active) }
            return ExternalInputStatusDto(
                active = active,
                instanceId = if (active) instanceId else null,
                grabbedCount = if (active) grabbed.size else 0,
                grabbedKeyboard = active && grabbed.any { it.isKeyboard },
                grabbedMouse = active && grabbed.any { it.isMouse },
                grabEpoch = grabEpoch,
                releasedByHotkey = releasedByHotkey,
                devices = grabbed,
            )
        }

        fun list(): ExternalInputStatusDto {
            listCalls++
            return snapshot()
        }

        fun setGrab(instId: Int, enabled: Boolean): ExternalInputStatusDto {
            grabCalls.add(instId to enabled)
            if (enabled && devices.isNotEmpty()) {
                active = true; instanceId = instId; grabEpoch++; releasedByHotkey = false
            } else {
                active = false; instanceId = null
            }
            return snapshot()
        }
    }

    private fun prepareFocusedDesktop(ctrl: ExternalInputController, autoCapture: Boolean = false) {
        ctrl.updateHostState(daemonConnected = true, autoCaptureEnabled = autoCapture)
        ctrl.updateDesktopConnection(desktopConnected = true, desktopInstanceId = 1)
        ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false)
        ctrl.updateAppLifecycle(desktopTabActive = true, activityResumed = true, modalOpen = false)
    }

    @Test
    fun computeShouldGrabTruthTableCoversEveryAntiLockoutCondition() {
        val base = ExternalInputLeaseInput(
            userGrabRequested = true,
            daemonConnected = true,
            desktopTabActive = true,
            desktopConnected = true,
            desktopInstanceId = 1,
            activityResumed = true,
            hasWindowFocus = true,
            hudMenuExpanded = false,
            anyModalDialogOpen = false,
            screenOff = false,
        )
        assertTrue(computeShouldGrab(base, hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(userGrabRequested = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base, hasExternalDevices = false))
        assertFalse(computeShouldGrab(base.copy(daemonConnected = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(desktopTabActive = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(desktopConnected = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(desktopInstanceId = null), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(activityResumed = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(hasWindowFocus = false), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(hudMenuExpanded = true), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(anyModalDialogOpen = true), hasExternalDevices = true))
        assertFalse(computeShouldGrab(base.copy(screenOff = true), hasExternalDevices = true))
    }

    @Test
    fun transientSuspendUngrabsImmediatelyAndResumesOnDismiss() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val rpc = FakeRpcState(listOf(usbKeyboard, btMouse))
        val mouseCallbacks = mutableListOf<Boolean>()
        val ctrl = ExternalInputController(
            scope = ctrlScope, onGrabbedMouseChanged = { mouseCallbacks.add(it) },
            reconcilerDispatcher = dispatcher, listDevicesRpc = { rpc.list() },
            setGrabRpc = { id, en, _, _, _ -> rpc.setGrab(id, en) },
        )
        try {
            prepareFocusedDesktop(ctrl); runCurrent()
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            assertTrue(ctrl.state.value.grabbedMouse)
            assertEquals(1L, ctrl.state.value.firstCaptureHintEpoch)
            assertEquals(listOf(1 to true), rpc.grabCalls)
            assertEquals(listOf(true), mouseCallbacks)

            // HUD expanded -> transient suspend (ungrab, keep userGrabRequested = true)
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = true, desktopModalOpen = false)
            runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            assertTrue(ctrl.state.value.userGrabRequested)
            assertEquals(listOf(1 to true, 1 to false), rpc.grabCalls)
            assertEquals(listOf(true, false), mouseCallbacks)

            // HUD closed -> resumes cleanly without bumping firstCaptureHintEpoch again
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false)
            runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            assertEquals(1L, ctrl.state.value.firstCaptureHintEpoch)
            assertEquals(listOf(1 to true, 1 to false, 1 to true), rpc.grabCalls)

            // Notification shade (activityResumed=true, hasWindowFocus=false) -> suspend & resume
            ctrl.updateDesktopLease(hasWindowFocus = false, hudMenuExpanded = false, desktopModalOpen = false)
            runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            assertTrue(ctrl.state.value.userGrabRequested)
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false)
            runCurrent()
            assertTrue(ctrl.state.value.captureActive)

            // Desktop modal open -> suspend & resume; rapid flip before reconciler runs coalesces to 0 RPCs
            val callsBeforeFlip = rpc.grabCalls.size
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = true)
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false)
            runCurrent()
            assertEquals(callsBeforeFlip, rpc.grabCalls.size)
            assertTrue(ctrl.state.value.captureActive)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun deepExitUngrabsAndClearsUserGrabRequested() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val rpc = FakeRpcState(listOf(usbKeyboard, btMouse))
        val ctrl = ExternalInputController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher,
            listDevicesRpc = { rpc.list() }, setGrabRpc = { id, en, _, _, _ -> rpc.setGrab(id, en) },
        )
        try {
            prepareFocusedDesktop(ctrl); runCurrent()

            // 1. Backgrounding activity (activityResumed = false) clears userGrabRequested
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            ctrl.updateAppLifecycle(desktopTabActive = true, activityResumed = false, modalOpen = false)
            runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            assertFalse(ctrl.state.value.userGrabRequested)
            assertEquals(1 to false, rpc.grabCalls.last())
            ctrl.updateAppLifecycle(desktopTabActive = true, activityResumed = true, modalOpen = false)
            runCurrent()
            assertFalse("Returning from background must NOT re-grab", ctrl.state.value.captureActive)

            // 2. Screen off immediately ungrabs and clears userGrabRequested
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            ctrl.onScreenStateChanged(screenOff = true)
            assertFalse(ctrl.state.value.captureActive)
            assertFalse(ctrl.state.value.userGrabRequested)
            runCurrent()
            assertEquals(1 to false, rpc.grabCalls.last())
            ctrl.onScreenStateChanged(screenOff = false); runCurrent()
            assertFalse(ctrl.state.value.captureActive)

            // 3. Leaving Desktop tab clears userGrabRequested
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            ctrl.updateAppLifecycle(desktopTabActive = false, activityResumed = true, modalOpen = false)
            runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            assertFalse(ctrl.state.value.userGrabRequested)
            ctrl.updateAppLifecycle(desktopTabActive = true, activityResumed = true, modalOpen = false)
            runCurrent()
            assertFalse(ctrl.state.value.captureActive)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun autoCaptureArmsOncePerVisitWithoutBounceAfterReleaseOrHotkey() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val rpc = FakeRpcState(listOf(usbKeyboard, btMouse))
        val ctrl = ExternalInputController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher,
            listDevicesRpc = { rpc.list() }, setGrabRpc = { id, en, _, _, _ -> rpc.setGrab(id, en) },
        )
        try {
            prepareFocusedDesktop(ctrl, autoCapture = true); runCurrent()
            assertTrue("Auto-capture must arm on Desktop entry", ctrl.state.value.captureActive)

            // Explicit Release suppresses auto-capture for the remainder of this Desktop visit
            ctrl.setCaptureRequested(false); runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = true, desktopModalOpen = false); runCurrent()
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false); runCurrent()
            ctrl.refreshDevices(); runCurrent()
            assertFalse("Auto-capture must NOT bounce back after Release", ctrl.state.value.captureActive)

            // Leaving Desktop tab and returning re-arms cleanly
            ctrl.updateAppLifecycle(desktopTabActive = false, activityResumed = true, modalOpen = false); runCurrent()
            ctrl.updateAppLifecycle(desktopTabActive = true, activityResumed = true, modalOpen = false); runCurrent()
            assertTrue("Auto-capture must re-arm on next Desktop visit", ctrl.state.value.captureActive)

            // Hotkey release (reason = 1) suppresses auto-capture for this visit, then re-arms after reconnect
            rpc.active = false; rpc.releasedByHotkey = true
            ctrl.onExternalInputReleased(NativeDisplayBridge.EVDEV_RELEASE_HOTKEY)
            assertFalse(ctrl.state.value.captureActive)
            assertFalse(ctrl.state.value.userGrabRequested)
            ctrl.updateDesktopLease(hasWindowFocus = false, hudMenuExpanded = false, desktopModalOpen = false); runCurrent()
            ctrl.updateDesktopLease(hasWindowFocus = true, hudMenuExpanded = false, desktopModalOpen = false); runCurrent()
            assertFalse("Auto-capture must NOT bounce back after hotkey", ctrl.state.value.captureActive)

            ctrl.updateDesktopConnection(desktopConnected = false, desktopInstanceId = 1); runCurrent()
            ctrl.updateDesktopConnection(desktopConnected = true, desktopInstanceId = 1); runCurrent()
            assertTrue("Auto-capture must re-arm after desktop reconnect", ctrl.state.value.captureActive)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun hotkeyPushAnd500msSelfHealingPollWorkWithZeroIdlePolling() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val rpc = FakeRpcState(listOf(usbKeyboard, btMouse))
        val mouseCallbacks = mutableListOf<Boolean>()
        val ctrl = ExternalInputController(
            scope = ctrlScope, onGrabbedMouseChanged = { mouseCallbacks.add(it) },
            reconcilerDispatcher = dispatcher, listDevicesRpc = { rpc.list() },
            setGrabRpc = { id, en, _, _, _ -> rpc.setGrab(id, en) },
        )
        try {
            prepareFocusedDesktop(ctrl); runCurrent()
            val idleCallsBefore = rpc.listCalls
            advanceTimeBy(5_000L); runCurrent()
            assertEquals("Zero background polling when idle", idleCallsBefore, rpc.listCalls)

            // Grab -> hotkey push immediately clears state, bumps epoch once, restores PointerIcon
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            rpc.active = false; rpc.releasedByHotkey = true
            ctrl.onExternalInputReleased(NativeDisplayBridge.EVDEV_RELEASE_HOTKEY)
            assertFalse(ctrl.state.value.userGrabRequested)
            assertFalse(ctrl.state.value.captureActive)
            assertEquals(1L, ctrl.state.value.releasedByHotkeyEpoch)
            assertEquals(listOf(true, false), mouseCallbacks)
            ctrl.refreshDevices(); runCurrent()
            assertEquals("Poll must not double-count handled hotkey", 1L, ctrl.state.value.releasedByHotkeyEpoch)

            // Re-grab -> missed push -> 500ms self-healing poll recovers and stops polling
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            rpc.active = false; rpc.releasedByHotkey = true
            advanceTimeBy(500L); runCurrent()
            assertFalse(ctrl.state.value.captureActive)
            assertFalse(ctrl.state.value.userGrabRequested)
            assertEquals(2L, ctrl.state.value.releasedByHotkeyEpoch)
            assertEquals(false, mouseCallbacks.last())
            val callsAfterHeal = rpc.listCalls
            advanceTimeBy(5_000L); runCurrent()
            assertEquals("Poll loop must stop immediately after release", callsAfterHeal, rpc.listCalls)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun keyboardOnlyCaptureKeepsGrabbedMouseFalseAndNeverHidesPointerIcon() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val rpc = FakeRpcState(listOf(usbKeyboard))
        val mouseCallbacks = mutableListOf<Boolean>()
        val ctrl = ExternalInputController(
            scope = ctrlScope, onGrabbedMouseChanged = { mouseCallbacks.add(it) },
            reconcilerDispatcher = dispatcher, listDevicesRpc = { rpc.list() },
            setGrabRpc = { id, en, _, _, _ -> rpc.setGrab(id, en) },
        )
        try {
            prepareFocusedDesktop(ctrl); runCurrent()
            ctrl.setCaptureRequested(true); runCurrent()
            assertTrue(ctrl.state.value.captureActive)
            assertTrue(ctrl.state.value.grabbedKeyboard)
            assertFalse(ctrl.state.value.grabbedMouse)
            assertEquals("PointerIcon must NOT be hidden for keyboard-only capture", emptyList<Boolean>(), mouseCallbacks)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun syncRemoteCursorPositionUpdatesPointerAndZoomEdgePanWithoutEcho() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val echoedMoves = mutableListOf<Pair<Int, Int>>()
        val viewportCallbacks = mutableListOf<DesktopViewportState>()
        var state = DesktopUiState(
            desktopWidth = 1920, desktopHeight = 1080,
            surfaceViewWidth = 1920, surfaceViewHeight = 1080,
            pointerX = 500, pointerY = 500,
        )
        try {
            val inputCtrl = DesktopInputController(
                scope = ctrlScope, displayHandleProvider = { 42L },
                desktopStateProvider = { state }, updateDesktop = { state = it(state) },
                onStatusBanner = {}, desktopInputDispatcher = dispatcher,
                sendPointerMoveFn = { _, x, y -> echoedMoves.add(x to y) },
                onViewportChanged = { viewportCallbacks.add(it) },
            )
            inputCtrl.syncRemoteCursorPosition(1200, 640)
            inputCtrl.syncRemoteCursorPosition(-50, 9999)
            advanceUntilIdle()
            assertEquals(0, state.pointerX)
            assertEquals(1079, state.pointerY)
            assertEquals("syncRemoteCursorPosition must NEVER echo nativeSendPointerMove", emptyList<Pair<Int, Int>>(), echoedMoves)

            state = state.copy(viewportState = DesktopViewportState(zoom = 2.0f, panX = 0f, panY = 0f))
            inputCtrl.syncRemoteCursorPosition(1500, 540)
            advanceUntilIdle()
            assertEquals(1500, state.pointerX)
            assertTrue("Zoomed viewport should pan left toward right-edge cursor", state.viewportState.panX < 0f)
            assertEquals(1, viewportCallbacks.size)
            assertEquals(emptyList<Pair<Int, Int>>(), echoedMoves)
        } finally {
            ctrlScope.cancel()
        }
    }

    @Test
    fun serializesExternalInputOpsAndDecodesExternalInputStatusMatchingAegisProto() {
        fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

        val listReq = parse(DaemonWireBuilder.listExternalInputDevices())
        assertEquals("list_external_input_devices", listReq["op"]?.jsonPrimitive?.content)

        val grabDefault = parse(DaemonWireBuilder.setExternalInputGrab(instanceId = 1, enabled = true))
        assertEquals("set_external_input_grab", grabDefault["op"]?.jsonPrimitive?.content)
        assertEquals(1, grabDefault["instance_id"]?.jsonPrimitive?.int)
        assertEquals(true, grabDefault["enabled"]?.jsonPrimitive?.boolean)
        assertEquals(true, grabDefault["grab_keyboard"]?.jsonPrimitive?.boolean)
        assertEquals(true, grabDefault["grab_mouse"]?.jsonPrimitive?.boolean)
        assertFalse("Null device_paths must be omitted on wire", grabDefault.containsKey("device_paths"))

        val grabCustom = parse(
            DaemonWireBuilder.setExternalInputGrab(
                instanceId = 2,
                enabled = true,
                grabKeyboard = true,
                grabMouse = false,
                devicePaths = listOf("/dev/input/event4"),
            )
        )
        assertEquals("set_external_input_grab", grabCustom["op"]?.jsonPrimitive?.content)
        assertEquals(2, grabCustom["instance_id"]?.jsonPrimitive?.int)
        assertEquals(false, grabCustom["grab_mouse"]?.jsonPrimitive?.boolean)
        assertEquals(listOf("/dev/input/event4"), grabCustom["device_paths"]!!.jsonArray.map { it.jsonPrimitive.content })

        val ungrab = parse(DaemonWireBuilder.setExternalInputGrab(instanceId = 1, enabled = false))
        assertEquals("set_external_input_grab", ungrab["op"]?.jsonPrimitive?.content)
        assertEquals(false, ungrab["enabled"]?.jsonPrimitive?.boolean)

        val resp = DaemonWireBuilder.decodeResponse(
            """
            {
              "status": "ok",
              "external_input": {
                "active": true,
                "instance_id": 1,
                "grabbed_count": 2,
                "grabbed_keyboard": true,
                "grabbed_mouse": true,
                "grab_epoch": 5,
                "released_by_hotkey": false,
                "devices": [
                  {
                    "path": "/dev/input/event4",
                    "name": "Keychron K2",
                    "bus": "usb",
                    "vendor_id": 1452,
                    "product_id": 591,
                    "is_keyboard": true,
                    "is_mouse": false,
                    "grabbed": true
                  },
                  {
                    "path": "/dev/input/event5",
                    "name": "MX Master 3S",
                    "bus": "bluetooth",
                    "vendor_id": 1133,
                    "product_id": 45089,
                    "is_keyboard": false,
                    "is_mouse": true,
                    "grabbed": true
                  }
                ]
              }
            }
            """.trimIndent()
        )
        assertEquals("ok", resp.status)
        val ext = resp.externalInput!!
        assertTrue(ext.active)
        assertEquals(1, ext.instanceId)
        assertEquals(2, ext.grabbedCount)
        assertTrue(ext.grabbedKeyboard)
        assertTrue(ext.grabbedMouse)
        assertEquals(5L, ext.grabEpoch)
        assertFalse(ext.releasedByHotkey)
        assertEquals(2, ext.devices.size)
        assertEquals("/dev/input/event4", ext.devices[0].path)
        assertEquals("usb", ext.devices[0].bus)
        assertEquals(1452, ext.devices[0].vendorId)
        assertTrue(ext.devices[0].isKeyboard)
        assertFalse(ext.devices[0].isMouse)
        assertEquals("bluetooth", ext.devices[1].bus)
        assertEquals(45089, ext.devices[1].productId)
        assertTrue(ext.devices[1].isMouse)
        assertTrue(ext.devices[1].grabbed)
    }
}
