package io.github.beingnoability.aegisbox.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.UsbActiveHolderDto
import io.github.beingnoability.aegisbox.core.UsbDetachOutcomeDto
import io.github.beingnoability.aegisbox.core.UsbDeviceInfoDto
import io.github.beingnoability.aegisbox.core.UsbDevicesSnapshotDto
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun UsbDeviceInfoDto.toUiInfo(): UsbDeviceUiInfo = UsbDeviceUiInfo(
    sysfsId, bus, devnum, vendorId, productId, productName, manufacturer, kind, devNode, ttyNodes, attachedInstanceId, attachedPaths,
)

fun UsbActiveHolderDto.toUiInfo(): UsbActiveHolderUiInfo = UsbActiveHolderUiInfo(pid = pid, comm = comm)

private fun UsbDeviceInfoDto.primaryGuestPath(): String =
    ttyNodes.firstOrNull { it.isNotBlank() } ?: attachedPaths.firstOrNull { it.isNotBlank() } ?: devNode.ifBlank { sysfsId }

private fun readAndroidUsbDeviceKeys(context: Context?): Set<String> =
    context?.let { ctx -> runCatching { ctx.getSystemService(UsbManager::class.java)?.deviceList?.keys?.toSet().orEmpty() }.getOrDefault(emptySet()) }.orEmpty()

private fun registerAndroidUsbDetachReceiver(context: Context?, onDetached: () -> Unit): (() -> Unit)? {
    val ctx = context ?: return null
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) onDetached()
        }
    }
    return runCatching {
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val unregister: () -> Unit = { try { ctx.unregisterReceiver(receiver) } catch (_: Throwable) {} }
        unregister
    }.getOrNull()
}

/**
 * Owns isolated Milestone 2 (P1a) USB passthrough state (`libusb` + stock `cdc_acm`), serialized
 * single-lane `aegisd` RPCs, 2-phase holder-safe detach prompts, and zero-popup 4-trigger hotplug:
 * telemetry piggyback, dynamic `ACTION_USB_DEVICE_DETACHED` (never `ATTACHED`), in-process
 * `UsbManager.deviceList.keys` diff while resumed with a running desktop host, and open-sheet poll.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class UsbPassthroughController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway? = null,
    private val context: Context? = null,
    appStateFlow: StateFlow<AegisUiState>? = null,
    private val listUsbRpc: suspend () -> UsbDevicesSnapshotDto = { daemon?.listUsbDevices() ?: UsbDevicesSnapshotDto() },
    private val attachUsbRpc: suspend (Int, String) -> UsbDevicesSnapshotDto = { id, sid -> daemon?.attachUsbDevice(id, sid) ?: UsbDevicesSnapshotDto() },
    private val detachUsbRpc: suspend (Int, String, Boolean) -> UsbDetachOutcomeDto = { id, sid, f -> daemon?.detachUsbDevice(id, sid, f) ?: UsbDetachOutcomeDto(sysfsId = sid) },
    private val instanceNameProvider: (Int) -> String = { "Host #$it" },
    private val usbKeySetProvider: () -> Set<String> = { readAndroidUsbDeviceKeys(context) },
    private val registerDetachReceiver: ((() -> Unit) -> (() -> Unit)?) = { cb -> registerAndroidUsbDetachReceiver(context, cb) },
    private val isDaemonConnected: (() -> Boolean)? = null,
    private val hasRunningDesktopHost: () -> Boolean = { false },
    private val reconcilerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val detachDebounceMs: Long = 100L,
    private val foregroundDiffPollMs: Long = 2_000L,
    private val sheetPollMs: Long = 1_500L,
) {
    private val _state = MutableStateFlow(UsbPassthroughUiState())
    val state: StateFlow<UsbPassthroughUiState> = _state.asStateFlow()

    private val lock = Any()
    private val rpcMutex = Mutex()
    private val refreshSignal = Channel<Unit>(Channel.CONFLATED)

    private var daemonConnected: Boolean = isDaemonConnected?.invoke() ?: false
    private var activityResumed = false; private var sheetVisible = false; private var closed = false
    private var connectionEpoch = 0L; private var lastObservedGen = 0L
    private var lastObservedUsbKeys: Set<String>? = null
    private var detachDebounceJob: Job? = null; private var foregroundDiffJob: Job? = null; private var sheetPollJob: Job? = null
    private var unregisterDetachReceiver: (() -> Unit)? = null

    init {
        scope.launch(reconcilerDispatcher) { for (u in refreshSignal) if (u == Unit) executeRefresh() }
        unregisterDetachReceiver = runCatching { registerDetachReceiver { scheduleDebouncedRefresh() } }.getOrNull()
        appStateFlow?.let { f ->
            scope.launch { f.collect { st -> setDaemonConnected(st.daemonConnected); synchronized(lock) { syncForegroundWatcherLocked() } } }
        }
    }

    private fun isConnectedLocked(): Boolean = daemonConnected && (isDaemonConnected?.invoke() ?: true)

    fun setDaemonConnected(connected: Boolean) {
        var triggerInitialRefresh = false
        synchronized(lock) {
            if (closed || daemonConnected == connected) return
            daemonConnected = connected
            if (connected) {
                triggerInitialRefresh = true
                if (sheetVisible) startSheetPollLocked()
                syncForegroundWatcherLocked()
            } else {
                connectionEpoch++; lastObservedGen = 0L; lastObservedUsbKeys = null; cancelPollsLocked()
                _state.update { it.copy(generation = 0L, devices = emptyList(), busySysfsId = null, pendingForceDetach = null) }
            }
        }
        if (triggerInitialRefresh) refreshDevices()
    }

    fun setActivityResumed(resumed: Boolean) {
        synchronized(lock) {
            if (closed || activityResumed == resumed) return
            activityResumed = resumed; syncForegroundWatcherLocked()
        }
    }

    fun setSheetVisible(visible: Boolean) {
        var shouldRefresh = false
        synchronized(lock) {
            if (closed || sheetVisible == visible) return
            sheetVisible = visible
            if (visible && isConnectedLocked()) { shouldRefresh = true; startSheetPollLocked() } else cancelSheetPollLocked()
        }
        if (shouldRefresh) refreshDevices()
    }

    fun onTelemetrySignal(generation: Long, eligibleCount: Int) {
        val shouldRefresh = synchronized(lock) {
            if (closed || !isConnectedLocked()) return
            generation != lastObservedGen || (eligibleCount > 0) != _state.value.hasEligibleDevices
        }
        if (shouldRefresh) refreshDevices()
    }

    fun refreshDevices() {
        synchronized(lock) { if (closed || !isConnectedLocked()) return }
        refreshSignal.trySend(Unit)
    }

    fun attach(instanceId: Int, sysfsId: String) = launchBusyOp(sysfsId, clearPromptBefore = true) { myEpoch, _ ->
        val snap = attachUsbRpc(instanceId, sysfsId)
        val primaryPath = snap.devices.firstOrNull { it.sysfsId == sysfsId }?.primaryGuestPath() ?: sysfsId
        val instName = instanceNameProvider(instanceId).ifBlank { "Host #$instanceId" }
        applySnapshot(snap, myEpoch, UiText.Res(R.string.usb_msg_attached_fmt, instName, primaryPath), null, true)
    }

    fun detach(instanceId: Int, sysfsId: String, forceKillHolders: Boolean = false) =
        launchBusyOp(sysfsId, clearPromptBefore = false) { myEpoch, priorDevice ->
            val outcome = detachUsbRpc(instanceId, sysfsId, forceKillHolders)
            val targetDev = outcome.snapshot.devices.firstOrNull { it.sysfsId == sysfsId }?.toUiInfo()
                ?: priorDevice ?: UsbDeviceUiInfo(sysfsId, 0, 0, 0, 0, sysfsId, "", "vendor_raw", "")
            if (!outcome.detached && outcome.activeHolders.isNotEmpty()) {
                val prompt = UsbForceDetachPrompt(instanceId, targetDev, outcome.activeHolders.map { it.toUiInfo() })
                applySnapshot(outcome.snapshot, myEpoch, null, prompt, true)
            } else {
                val displayName = targetDev.productName.ifBlank { targetDev.devNode.ifBlank { targetDev.sysfsId } }
                applySnapshot(outcome.snapshot, myEpoch, UiText.Res(R.string.usb_msg_detached_fmt, displayName), null, true)
            }
        }

    fun dismissForceDetachPrompt() = _state.update { if (it.pendingForceDetach == null) it else it.copy(pendingForceDetach = null) }
    fun consumeBanner(eventId: Long) = _state.update { cur -> if (cur.lastBannerEventId == eventId) cur.copy(lastBanner = null) else cur }

    fun close() {
        val unregister: (() -> Unit)?
        synchronized(lock) {
            if (closed) return
            closed = true; connectionEpoch++; cancelPollsLocked()
            unregister = unregisterDetachReceiver; unregisterDetachReceiver = null
        }
        unregister?.invoke(); refreshSignal.close()
    }

    private fun launchBusyOp(sysfsId: String, clearPromptBefore: Boolean, op: suspend (Long, UsbDeviceUiInfo?) -> Unit) {
        val priorDevice: UsbDeviceUiInfo?
        val myEpoch = synchronized(lock) {
            if (closed || !isConnectedLocked() || _state.value.busySysfsId != null) return
            priorDevice = _state.value.devices.firstOrNull { it.sysfsId == sysfsId }
            _state.update { it.copy(busySysfsId = sysfsId, pendingForceDetach = if (clearPromptBefore) null else it.pendingForceDetach) }
            connectionEpoch
        }
        scope.launch(reconcilerDispatcher) {
            rpcMutex.withLock {
                try {
                    op(myEpoch, priorDevice)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    synchronized(lock) {
                        if (!closed && myEpoch == connectionEpoch && isConnectedLocked()) {
                            _state.update { cur -> cur.copy(lastBanner = UiText.Dynamic(msg), lastBannerEventId = cur.lastBannerEventId + 1L) }
                        }
                    }
                } finally {
                    _state.update { cur -> if (cur.busySysfsId == sysfsId) cur.copy(busySysfsId = null) else cur }
                }
            }
        }
    }

    private suspend fun executeRefresh() {
        rpcMutex.withLock {
            val myEpoch = synchronized(lock) { if (closed || !isConnectedLocked()) return; connectionEpoch }
            val snap = try { listUsbRpc() } catch (e: CancellationException) { throw e } catch (_: Throwable) { return }
            applySnapshot(snap, myEpoch, banner = null, forceDetachOverride = null, overrideForceDetach = false)
        }
    }

    private fun applySnapshot(
        snapshot: UsbDevicesSnapshotDto, expectedEpoch: Long, banner: UiText?,
        forceDetachOverride: UsbForceDetachPrompt?, overrideForceDetach: Boolean,
    ) {
        synchronized(lock) {
            if (closed || expectedEpoch != connectionEpoch || !isConnectedLocked()) return
            lastObservedGen = snapshot.generation
            val mapped = snapshot.devices.map { it.toUiInfo() }
            _state.update { cur ->
                val nextPrompt = if (overrideForceDetach) forceDetachOverride else cur.pendingForceDetach?.takeIf { p ->
                    mapped.any { it.sysfsId == p.device.sysfsId && it.attachedInstanceId == p.instanceId }
                }
                cur.copy(
                    generation = snapshot.generation, devices = mapped, pendingForceDetach = nextPrompt,
                    lastBanner = banner ?: cur.lastBanner,
                    lastBannerEventId = if (banner != null) cur.lastBannerEventId + 1L else cur.lastBannerEventId,
                )
            }
        }
    }

    private fun scheduleDebouncedRefresh() {
        synchronized(lock) {
            if (closed || !isConnectedLocked()) return
            detachDebounceJob?.cancel()
            detachDebounceJob = scope.launch(reconcilerDispatcher) { delay(detachDebounceMs); refreshDevices() }
        }
    }

    private fun syncForegroundWatcherLocked() {
        if (closed || !activityResumed || !isConnectedLocked() || !hasRunningDesktopHost()) {
            foregroundDiffJob?.cancel(); foregroundDiffJob = null; return
        }
        if (foregroundDiffJob?.isActive == true) return
        foregroundDiffJob = scope.launch(reconcilerDispatcher) {
            val initialKeys = runCatching { usbKeySetProvider() }.getOrDefault(emptySet())
            val prevKeys = synchronized(lock) { lastObservedUsbKeys.also { lastObservedUsbKeys = initialKeys } }
            if (prevKeys != null && initialKeys != prevKeys) refreshDevices()
            var lastKeys = initialKeys
            while (isActive) {
                delay(foregroundDiffPollMs)
                if (!synchronized(lock) { !closed && activityResumed && isConnectedLocked() && hasRunningDesktopHost() }) break
                val curKeys = runCatching { usbKeySetProvider() }.getOrDefault(emptySet())
                if (curKeys != lastKeys) { lastKeys = curKeys; synchronized(lock) { lastObservedUsbKeys = curKeys }; refreshDevices() }
            }
        }
    }

    private fun startSheetPollLocked() {
        if (closed || sheetPollJob?.isActive == true) return
        sheetPollJob = scope.launch(reconcilerDispatcher) {
            while (isActive) {
                delay(sheetPollMs)
                if (!synchronized(lock) { !closed && sheetVisible && isConnectedLocked() }) break
                refreshDevices()
            }
        }
    }

    private fun cancelSheetPollLocked() { sheetPollJob?.cancel(); sheetPollJob = null }
    private fun cancelPollsLocked() {
        detachDebounceJob?.cancel(); detachDebounceJob = null
        foregroundDiffJob?.cancel(); foregroundDiffJob = null
        cancelSheetPollLocked()
    }
}
