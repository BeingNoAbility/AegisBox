package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonWireBuilder
import io.github.beingnoability.aegisbox.core.UsbActiveHolderDto
import io.github.beingnoability.aegisbox.core.UsbDetachOutcomeDto
import io.github.beingnoability.aegisbox.core.UsbDeviceInfoDto
import io.github.beingnoability.aegisbox.core.UsbDevicesSnapshotDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class UsbPassthroughControllerTest {

    private fun rp2040(attachedTo: Int? = null) = UsbDeviceInfoDto(
        sysfsId = "3-1", bus = 3, devnum = 2, vendorId = 0x2e8a, productId = 0x000a,
        productName = "Virtual RP2040 CDC-ACM", manufacturer = "Raspberry Pi", kind = "cdc_serial",
        devNode = "/dev/bus/usb/003/002", ttyNodes = listOf("/dev/ttyACM0"), attachedInstanceId = attachedTo,
        attachedPaths = if (attachedTo != null) listOf("/dev/ttyACM0", "/dev/bus/usb/003/002") else emptyList(),
    )

    private fun stlink(attachedTo: Int? = null) = UsbDeviceInfoDto(
        sysfsId = "3-2", bus = 3, devnum = 4, vendorId = 0x0483, productId = 0x3748,
        productName = "ST-LINK/V2", manufacturer = "STMicroelectronics", kind = "vendor_raw",
        devNode = "/dev/bus/usb/003/004", ttyNodes = emptyList(), attachedInstanceId = attachedTo,
        attachedPaths = if (attachedTo != null) listOf("/dev/bus/usb/003/004") else emptyList(),
    )

    @Test
    fun wireContractSerializesRequestsAndDecodesSnapshotsOutcomesAndListInstancesPiggyback() {
        fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

        val listReq = parse(DaemonWireBuilder.listUsbDevices())
        assertEquals("list_usb_devices", listReq["op"]?.jsonPrimitive?.content)

        val attachReq = parse(DaemonWireBuilder.attachUsbDevice(instanceId = 1, sysfsId = "3-1"))
        assertEquals("attach_usb_device", attachReq["op"]?.jsonPrimitive?.content)
        assertEquals(1, attachReq["instance_id"]?.jsonPrimitive?.int)
        assertEquals("3-1", attachReq["sysfs_id"]?.jsonPrimitive?.content)

        val detachDefault = parse(DaemonWireBuilder.detachUsbDevice(instanceId = 1, sysfsId = "3-1"))
        assertEquals("detach_usb_device", detachDefault["op"]?.jsonPrimitive?.content)
        assertEquals(1, detachDefault["instance_id"]?.jsonPrimitive?.int)
        assertEquals("3-1", detachDefault["sysfs_id"]?.jsonPrimitive?.content)
        assertEquals(false, detachDefault["force_kill_holders"]?.jsonPrimitive?.boolean)

        val detachForce = parse(DaemonWireBuilder.detachUsbDevice(instanceId = 2, sysfsId = "3-2", forceKillHolders = true))
        assertEquals("detach_usb_device", detachForce["op"]?.jsonPrimitive?.content)
        assertEquals(2, detachForce["instance_id"]?.jsonPrimitive?.int)
        assertEquals("3-2", detachForce["sysfs_id"]?.jsonPrimitive?.content)
        assertEquals(true, detachForce["force_kill_holders"]?.jsonPrimitive?.boolean)

        // ListInstances piggyback fields + UsbDevicesSnapshotDto + UsbDetachOutcomeDto decode
        val listInstancesResp = DaemonWireBuilder.decodeResponse(
            """{"status":"ok","instances":[],"usb_generation":9,"usb_eligible_count":2}"""
        )
        assertEquals("ok", listInstancesResp.status)
        assertEquals(9L, listInstancesResp.usbGeneration)
        assertEquals(2, listInstancesResp.usbEligibleCount)

        val usbResp = DaemonWireBuilder.decodeResponse(
            """
            {
              "status": "ok",
              "usb": {
                "generation": 4,
                "devices": [
                  {
                    "sysfs_id": "3-1", "bus": 3, "devnum": 2, "vendor_id": 11914, "product_id": 10,
                    "product_name": "Virtual RP2040 CDC-ACM", "manufacturer": "Raspberry Pi",
                    "kind": "cdc_serial", "dev_node": "/dev/bus/usb/003/002", "tty_nodes": ["/dev/ttyACM0"],
                    "attached_instance_id": 1, "attached_paths": ["/dev/ttyACM0", "/dev/bus/usb/003/002"]
                  },
                  {
                    "sysfs_id": "3-2", "bus": 3, "devnum": 4, "vendor_id": 1155, "product_id": 14152,
                    "kind": "non_boot_hid", "dev_node": "/dev/bus/usb/003/004"
                  }
                ]
              },
              "usb_detach": {
                "sysfs_id": "3-1", "detached": false, "nodes_removed": true,
                "active_holders": [{ "pid": 4321, "comm": "openocd" }],
                "snapshot": { "generation": 5, "devices": [] }
              }
            }
            """.trimIndent()
        )
        val snap = usbResp.usb!!
        assertEquals(4L, snap.generation)
        assertEquals(2, snap.devices.size)
        val d0 = snap.devices[0]
        assertEquals("3-1", d0.sysfsId)
        assertEquals(0x2e8a, d0.vendorId)
        assertEquals(0x000a, d0.productId)
        assertEquals("cdc_serial", d0.kind)
        assertEquals(listOf("/dev/ttyACM0"), d0.ttyNodes)
        assertEquals(1, d0.attachedInstanceId)
        assertEquals(listOf("/dev/ttyACM0", "/dev/bus/usb/003/002"), d0.attachedPaths)
        assertEquals("2e8a", d0.toUiInfo().vidHex)
        assertEquals("000a", d0.toUiInfo().pidHex)
        val d1 = snap.devices[1]
        assertEquals("non_boot_hid", d1.kind)
        assertEquals("", d1.productName)
        assertNull(d1.attachedInstanceId)
        assertEquals(emptyList<String>(), d1.ttyNodes)

        val outcome = usbResp.usbDetach!!
        assertEquals("3-1", outcome.sysfsId)
        assertFalse(outcome.detached)
        assertTrue(outcome.nodesRemoved)
        assertEquals(listOf(UsbActiveHolderDto(4321, "openocd")), outcome.activeHolders)
        assertEquals(5L, outcome.snapshot.generation)
    }

    @Test
    fun telemetrySignalDeduplicatesUnchangedGenerationAndRefreshesOnChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        var listCalls = 0
        var nextSnap = UsbDevicesSnapshotDto(generation = 0L, devices = emptyList())
        val ctrl = UsbPassthroughController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher, listUsbRpc = { listCalls++; nextSnap },
        )
        try {
            // While disconnected, telemetry signals never fire RPCs
            ctrl.onTelemetrySignal(generation = 3L, eligibleCount = 1); runCurrent()
            assertEquals(0, listCalls)

            // Connecting performs 1 initial refresh
            ctrl.setDaemonConnected(true); runCurrent()
            assertEquals(1, listCalls)

            // Unchanged generation + eligibleCount -> 0 redundant RPCs
            ctrl.onTelemetrySignal(generation = 0L, eligibleCount = 0)
            ctrl.onTelemetrySignal(generation = 0L, eligibleCount = 0)
            runCurrent()
            assertEquals(1, listCalls)

            // New generation -> triggers exactly 1 refresh
            nextSnap = UsbDevicesSnapshotDto(generation = 2L, devices = listOf(rp2040()))
            ctrl.onTelemetrySignal(generation = 2L, eligibleCount = 1); runCurrent()
            assertEquals(2, listCalls)
            assertEquals(2L, ctrl.state.value.generation)
            assertTrue(ctrl.state.value.hasEligibleDevices)

            // Repeating gen=2, count=1 -> 0 redundant RPCs
            ctrl.onTelemetrySignal(generation = 2L, eligibleCount = 1); runCurrent()
            assertEquals(2, listCalls)

            // Eligible count mismatch (0 vs hasEligibleDevices=true) refreshes even with same generation
            nextSnap = UsbDevicesSnapshotDto(generation = 2L, devices = emptyList())
            ctrl.onTelemetrySignal(generation = 2L, eligibleCount = 0); runCurrent()
            assertEquals(3, listCalls)
            assertFalse(ctrl.state.value.hasEligibleDevices)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun inProcessUsbKeySetDiffRunsZeroIdleRpcsAndRefreshesImmediatelyOnKeyChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        var listCalls = 0; var keyReads = 0; var currentKeys = setOf<String>(); var runningDesktop = true
        val ctrl = UsbPassthroughController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher,
            isDaemonConnected = { true }, hasRunningDesktopHost = { runningDesktop },
            usbKeySetProvider = { keyReads++; currentKeys },
            listUsbRpc = { listCalls++; UsbDevicesSnapshotDto(generation = listCalls.toLong(), devices = listOf(rp2040())) },
        )
        try {
            ctrl.setActivityResumed(true); runCurrent()
            assertEquals(0, listCalls)
            assertEquals(1, keyReads)

            // Sitting idle for 8 seconds with unchanged keys -> 0 aegisd RPCs!
            advanceTimeBy(8_000L); runCurrent()
            assertEquals("Unchanged deviceList.keys must emit 0 aegisd RPCs", 0, listCalls)
            assertTrue(keyReads >= 4)

            // User plugs in USB device while sitting on Terminal/Desktop -> next 2s diff refreshes!
            currentKeys = setOf("/dev/bus/usb/003/002")
            advanceTimeBy(2_000L); runCurrent()
            assertEquals(1, listCalls)
            assertEquals(1, ctrl.state.value.devices.size)

            // Further idle time with same key set -> still 0 additional RPCs
            advanceTimeBy(6_000L); runCurrent()
            assertEquals(1, listCalls)

            // Pausing activity stops polling completely
            val readsBeforePause = keyReads
            ctrl.setActivityResumed(false); runCurrent()
            advanceTimeBy(10_000L); runCurrent()
            assertEquals("Paused activity must stop key-diff watcher", readsBeforePause, keyReads)

            // Unplugging while paused is detected immediately on resume
            currentKeys = emptySet()
            ctrl.setActivityResumed(true); runCurrent()
            assertEquals(2, listCalls)

            // Stopping last desktop host terminates watcher on next tick
            runningDesktop = false
            advanceTimeBy(2_000L); runCurrent()
            val readsAfterHostStop = keyReads
            advanceTimeBy(10_000L); runCurrent()
            assertEquals(readsAfterHostStop, keyReads)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun attachSetsBusyUpdatesSnapshotEmitsPrimaryPathBannerAndHandlesError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val gate = CompletableDeferred<UsbDevicesSnapshotDto>()
        var failNext = false
        val ctrl = UsbPassthroughController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher, isDaemonConnected = { true },
            instanceNameProvider = { id -> if (id == 1) "Ubuntu Dev" else "Host #$id" },
            attachUsbRpc = { id, sid ->
                if (failNext) throw IOException("device already attached to another host")
                if (sid == "3-1") gate.await() else UsbDevicesSnapshotDto(3L, listOf(rp2040(1), stlink(id)))
            },
        )
        try {
            // In-flight attach sets busySysfsId and ignores concurrent double-tap
            ctrl.attach(1, "3-1")
            assertEquals("3-1", ctrl.state.value.busySysfsId)
            ctrl.attach(1, "3-2"); runCurrent()
            assertEquals("3-1", ctrl.state.value.busySysfsId)

            // Complete CDC-ACM attach -> prefers /dev/ttyACM0 in banner and clears busySysfsId
            gate.complete(UsbDevicesSnapshotDto(2L, listOf(rp2040(attachedTo = 1))))
            runCurrent()
            assertNull(ctrl.state.value.busySysfsId)
            assertEquals(1, ctrl.state.value.attachedCountFor(1))
            assertEquals(UiText.Res(R.string.usb_msg_attached_fmt, "Ubuntu Dev", "/dev/ttyACM0"), ctrl.state.value.lastBanner)
            val ev1 = ctrl.state.value.lastBannerEventId
            assertTrue(ev1 > 0L)
            ctrl.consumeBanner(ev1)
            assertNull(ctrl.state.value.lastBanner)

            // Vendor-raw attach -> falls back to attachedPaths / devNode (/dev/bus/usb/003/004)
            ctrl.attach(1, "3-2"); runCurrent()
            assertEquals(UiText.Res(R.string.usb_msg_attached_fmt, "Ubuntu Dev", "/dev/bus/usb/003/004"), ctrl.state.value.lastBanner)

            // Attach error -> clears busySysfsId in finally and surfaces UiText.Dynamic(msg)
            failNext = true
            ctrl.attach(2, "3-2"); runCurrent()
            assertNull(ctrl.state.value.busySysfsId)
            assertEquals(UiText.Dynamic("device already attached to another host"), ctrl.state.value.lastBanner)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun gracefulDetachWithActiveHoldersPromptsForceKillThenCleanlyDetaches() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        val detachCalls = mutableListOf<Triple<Int, String, Boolean>>()
        val ctrl = UsbPassthroughController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher, isDaemonConnected = { true },
            listUsbRpc = { UsbDevicesSnapshotDto(1L, listOf(stlink(attachedTo = 1))) },
            detachUsbRpc = { id, sid, force ->
                detachCalls.add(Triple(id, sid, force))
                if (!force) {
                    UsbDetachOutcomeDto(
                        sysfsId = sid, detached = false, nodesRemoved = true,
                        activeHolders = listOf(UsbActiveHolderDto(4321, "openocd")),
                        snapshot = UsbDevicesSnapshotDto(2L, listOf(stlink(attachedTo = 1))),
                    )
                } else {
                    UsbDetachOutcomeDto(
                        sysfsId = sid, detached = true, nodesRemoved = true, activeHolders = emptyList(),
                        snapshot = UsbDevicesSnapshotDto(3L, listOf(stlink(attachedTo = null))),
                    )
                }
            },
        )
        try {
            ctrl.refreshDevices(); runCurrent()
            assertEquals(1, ctrl.state.value.attachedCountFor(1))

            // Phase 1: graceful detach detects active raw-usbfs holder -> sets pendingForceDetach
            ctrl.detach(1, "3-2", forceKillHolders = false); runCurrent()
            assertNull(ctrl.state.value.busySysfsId)
            val prompt = ctrl.state.value.pendingForceDetach!!
            assertEquals(1, prompt.instanceId)
            assertEquals("3-2", prompt.device.sysfsId)
            assertEquals(listOf(UsbActiveHolderUiInfo(4321, "openocd")), prompt.holders)
            assertNull("Must not emit detached banner while awaiting force-detach confirmation", ctrl.state.value.lastBanner)

            // Dismissing prompt clears it cleanly
            ctrl.dismissForceDetachPrompt()
            assertNull(ctrl.state.value.pendingForceDetach)

            // Re-trigger prompt, then confirm forceKillHolders = true -> clean detach + banner
            ctrl.detach(1, "3-2", forceKillHolders = false); runCurrent()
            assertNotNull(ctrl.state.value.pendingForceDetach)
            ctrl.detach(1, "3-2", forceKillHolders = true); runCurrent()
            assertNull(ctrl.state.value.pendingForceDetach)
            assertEquals(0, ctrl.state.value.attachedCountFor(1))
            assertEquals(UiText.Res(R.string.usb_msg_detached_fmt, "ST-LINK/V2"), ctrl.state.value.lastBanner)
            assertEquals(listOf(Triple(1, "3-2", false), Triple(1, "3-2", false), Triple(1, "3-2", true)), detachCalls)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }

    @Test
    fun sheetPollDetachBroadcastDebounceDaemonDisconnectResetAndCloseCleanup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ctrlScope = CoroutineScope(SupervisorJob() + dispatcher)
        var listCalls = 0; var detachCallback: (() -> Unit)? = null; var unregisterCount = 0
        val ctrl = UsbPassthroughController(
            scope = ctrlScope, reconcilerDispatcher = dispatcher,
            registerDetachReceiver = { cb -> detachCallback = cb; { unregisterCount++ } },
            listUsbRpc = { listCalls++; UsbDevicesSnapshotDto(listCalls.toLong(), listOf(rp2040(attachedTo = 1))) },
            detachUsbRpc = { _, sid, _ ->
                UsbDetachOutcomeDto(
                    sysfsId = sid, detached = false, nodesRemoved = true,
                    activeHolders = listOf(UsbActiveHolderDto(77, "picotool")),
                    snapshot = UsbDevicesSnapshotDto(9L, listOf(rp2040(attachedTo = 1))),
                )
            },
        )
        try {
            val onDetached = detachCallback
            assertNotNull("Detach receiver must be registered", onDetached)
            ctrl.setDaemonConnected(true); runCurrent()
            assertEquals(1, listCalls)

            // Multiple rapid ACTION_USB_DEVICE_DETACHED broadcasts debounce into 1 refresh after 100ms
            onDetached!!.invoke()
            advanceTimeBy(50L); runCurrent()
            onDetached.invoke()
            advanceTimeBy(50L); runCurrent()
            assertEquals("Debounce timer should reset on second broadcast", 1, listCalls)
            advanceTimeBy(50L); runCurrent()
            assertEquals(2, listCalls)

            // Open sheet -> immediate refresh + 1500ms polling strictly while visible
            ctrl.setSheetVisible(true); runCurrent()
            assertEquals(3, listCalls)
            advanceTimeBy(1_500L); runCurrent()
            assertEquals(4, listCalls)
            advanceTimeBy(1_500L); runCurrent()
            assertEquals(5, listCalls)
            ctrl.setSheetVisible(false); runCurrent()
            advanceTimeBy(6_000L); runCurrent()
            assertEquals("Sheet poll must stop immediately on close", 5, listCalls)

            // Populate pendingForceDetach then disconnect daemon -> clears devices, busy, prompt & cancels polls
            ctrl.detach(1, "3-1", forceKillHolders = false); runCurrent()
            assertNotNull(ctrl.state.value.pendingForceDetach)
            ctrl.setSheetVisible(true); runCurrent()
            val callsBeforeDisconnect = listCalls
            ctrl.setDaemonConnected(false); runCurrent()
            assertTrue(ctrl.state.value.devices.isEmpty())
            assertNull(ctrl.state.value.busySysfsId)
            assertNull(ctrl.state.value.pendingForceDetach)
            assertEquals(0L, ctrl.state.value.generation)
            advanceTimeBy(5_000L); runCurrent()
            assertEquals("No polling while daemon disconnected", callsBeforeDisconnect, listCalls)

            // close() unregisters receiver idempotently and ignores future actions
            ctrl.close(); ctrl.close()
            assertEquals(1, unregisterCount)
            ctrl.setDaemonConnected(true); runCurrent()
            assertEquals(callsBeforeDisconnect, listCalls)
        } finally {
            ctrl.close(); ctrlScope.cancel()
        }
    }
}
