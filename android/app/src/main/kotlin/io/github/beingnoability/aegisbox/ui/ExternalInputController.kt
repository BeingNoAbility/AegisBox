package io.github.beingnoability.aegisbox.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.ExternalInputStatusDto
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicBoolean

/** Pure snapshot of every lease condition governing exclusive external keyboard/mouse capture. */
data class ExternalInputLeaseInput(
    val userGrabRequested: Boolean = false,
    val daemonConnected: Boolean = false,
    val desktopTabActive: Boolean = false,
    val desktopConnected: Boolean = false,
    val desktopInstanceId: Int? = null,
    val activityResumed: Boolean = false,
    val hasWindowFocus: Boolean = false,
    val hudMenuExpanded: Boolean = false,
    val anyModalDialogOpen: Boolean = false,
    val screenOff: Boolean = false,
)

/** Pure anti-lockout predicate: `true` iff EVERY safety condition permits active `EVIOCGRAB`. */
fun computeShouldGrab(lease: ExternalInputLeaseInput, hasExternalDevices: Boolean): Boolean =
    lease.userGrabRequested && hasExternalDevices && lease.daemonConnected &&
        lease.desktopTabActive && lease.desktopConnected && lease.desktopInstanceId != null &&
        lease.activityResumed && lease.hasWindowFocus &&
        !lease.hudMenuExpanded && !lease.anyModalDialogOpen && !lease.screenOff

/**
 * Owns anti-lockout exclusive external keyboard/mouse capture lease, hotplug debouncing,
 * screen-off immediate ungrab, 500ms self-healing reconcile loop (only while active), and
 * serialized FIFO RPC coalescing with `aegisd`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ExternalInputController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway? = null,
    private val context: Context? = null,
    appStateFlow: StateFlow<AegisUiState>? = null,
    desktopStateFlow: StateFlow<DesktopUiState>? = null,
    private val onGrabbedMouseChanged: (Boolean) -> Unit = {},
    private val reconcilerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val listDevicesRpc: suspend () -> ExternalInputStatusDto = { daemon?.listExternalInputDevices() ?: ExternalInputStatusDto() },
    private val setGrabRpc: suspend (Int, Boolean, Boolean, Boolean, List<String>?) -> ExternalInputStatusDto = {
            id, en, kb, ms, paths -> daemon?.setExternalInputGrab(id, en, kb, ms, paths) ?: ExternalInputStatusDto()
    },
    private val hotplugDebounceMs: Long = 150L,
    private val reconcilePollMs: Long = 500L,
) {
    private val _state = MutableStateFlow(ExternalInputUiState())
    val state: StateFlow<ExternalInputUiState> = _state.asStateFlow()

    private val lock = Any()
    private val reconcileSignal = Channel<Unit>(Channel.CONFLATED)
    private val hostListenersRegistered = AtomicBoolean(false)

    private var lease = ExternalInputLeaseInput(); private var appModalOpen = false; private var desktopModalOpen = false
    private var autoCaptureEnabled = false; private var autoCaptureSuppressedForVisit = false; private var hotkeyHandledSinceLastActive = false
    private var shownFirstCaptureHint = false; private var lastGrabbedMouseNotified = false; private var appliedGrabActive = false
    private var appliedGrabInstId: Int? = null; private var urgentUngrabPending = false; private var pendingRefreshDevices = false
    private var pendingReconcilePoll = false; private var closed = false
    private var hotplugDebounceJob: Job? = null; private var reconcilePollJob: Job? = null
    private var inputManager: InputManager? = null; private var inputDeviceListener: InputManager.InputDeviceListener? = null; private var screenReceiver: BroadcastReceiver? = null

    init {
        scope.launch(reconcilerDispatcher) { for (u in reconcileSignal) if (u == Unit) reconcileOnce() }
        appStateFlow?.let { f -> scope.launch { f.collect { updateHostState(it.daemonConnected, it.desktopAutoCaptureExternalInput) } } }
        desktopStateFlow?.let { f -> scope.launch { f.collect { updateDesktopConnection(it.desktopConnected, it.desktopInstanceId) } } }
    }

    fun updateHostState(daemonConnected: Boolean, autoCaptureEnabled: Boolean) {
        var lostDaemon = false
        synchronized(lock) {
            if (closed || (lease.daemonConnected == daemonConnected && this.autoCaptureEnabled == autoCaptureEnabled)) return
            val becameConnected = !lease.daemonConnected && daemonConnected
            lostDaemon = lease.daemonConnected && !daemonConnected
            lease = lease.copy(daemonConnected = daemonConnected); this.autoCaptureEnabled = autoCaptureEnabled
            if (becameConnected) pendingRefreshDevices = true
            if (lostDaemon) { appliedGrabActive = false; appliedGrabInstId = null; urgentUngrabPending = false }
            evaluateLeaseLocked()
        }
        if (daemonConnected) ensureHostListenersRegistered()
        if (lostDaemon) clearActiveStateLocally(clearDevices = true)
    }

    fun updateDesktopConnection(desktopConnected: Boolean, desktopInstanceId: Int?) {
        synchronized(lock) {
            if (closed || (lease.desktopConnected == desktopConnected && lease.desktopInstanceId == desktopInstanceId)) return
            if (!lease.desktopConnected && desktopConnected && desktopInstanceId != null && lease.daemonConnected) pendingRefreshDevices = true
            lease = lease.copy(desktopConnected = desktopConnected, desktopInstanceId = desktopInstanceId); evaluateLeaseLocked()
        }
    }

    fun updateAppLifecycle(desktopTabActive: Boolean, activityResumed: Boolean, modalOpen: Boolean) {
        var enteringDesktop = false
        synchronized(lock) {
            if (closed || (lease.desktopTabActive == desktopTabActive && lease.activityResumed == activityResumed && appModalOpen == modalOpen)) return
            enteringDesktop = !lease.desktopTabActive && desktopTabActive; appModalOpen = modalOpen
            lease = lease.copy(desktopTabActive = desktopTabActive, activityResumed = activityResumed)
            if (enteringDesktop && lease.daemonConnected) pendingRefreshDevices = true
            evaluateLeaseLocked()
        }
        if (enteringDesktop) ensureHostListenersRegistered()
    }

    fun updateDesktopLease(hasWindowFocus: Boolean, hudMenuExpanded: Boolean, desktopModalOpen: Boolean) {
        synchronized(lock) {
            if (closed || (lease.hasWindowFocus == hasWindowFocus && lease.hudMenuExpanded == hudMenuExpanded && this.desktopModalOpen == desktopModalOpen)) return
            this.desktopModalOpen = desktopModalOpen; lease = lease.copy(hasWindowFocus = hasWindowFocus, hudMenuExpanded = hudMenuExpanded); evaluateLeaseLocked()
        }
    }

    fun onScreenStateChanged(screenOff: Boolean) {
        var clearLocal = false
        synchronized(lock) {
            if (closed || lease.screenOff == screenOff) return
            lease = lease.copy(screenOff = screenOff, userGrabRequested = if (screenOff) false else lease.userGrabRequested)
            if (screenOff && (appliedGrabActive || _state.value.captureActive)) { urgentUngrabPending = true; clearLocal = true }
            evaluateLeaseLocked()
        }
        if (clearLocal) clearActiveStateLocally(clearDevices = false)
    }

    fun refreshDevices() {
        ensureHostListenersRegistered()
        synchronized(lock) { if (closed || !lease.daemonConnected) return; pendingRefreshDevices = true }
        reconcileSignal.trySend(Unit)
    }

    fun toggleCapture() = setCaptureRequested(synchronized(lock) { !(lease.userGrabRequested || _state.value.captureActive) })

    fun setCaptureRequested(requested: Boolean) {
        synchronized(lock) {
            if (closed) return
            if (requested) {
                if (!isDeepExit(lease) && _state.value.hasExternalDevices) { lease = lease.copy(userGrabRequested = true); hotkeyHandledSinceLastActive = false }
                else if (lease.daemonConnected && !_state.value.hasExternalDevices) pendingRefreshDevices = true
            } else { lease = lease.copy(userGrabRequested = false); autoCaptureSuppressedForVisit = true }
            evaluateLeaseLocked()
        }
    }

    fun onExternalInputReleased(reason: Int) {
        val isHotkey = reason == NativeDisplayBridge.EVDEV_RELEASE_HOTKEY
        val isUnplug = reason == NativeDisplayBridge.EVDEV_RELEASE_UNPLUG
        var notifyMouseFalse = false
        synchronized(lock) {
            if (closed) return
            appliedGrabActive = false; appliedGrabInstId = null; urgentUngrabPending = false
            val bumpHotkey = isHotkey && !hotkeyHandledSinceLastActive
            if (isHotkey) { hotkeyHandledSinceLastActive = true; autoCaptureSuppressedForVisit = true; lease = lease.copy(userGrabRequested = false) }
            else if (isUnplug) { lease = lease.copy(userGrabRequested = false); if (lease.daemonConnected) pendingRefreshDevices = true }
            if (lastGrabbedMouseNotified) { lastGrabbedMouseNotified = false; notifyMouseFalse = true }
            _state.update { cur ->
                cur.copy(
                    userGrabRequested = lease.userGrabRequested, captureActive = false, grabbedKeyboard = false, grabbedMouse = false, grabbedCount = 0,
                    devices = cur.devices.map { if (it.grabbed) it.copy(grabbed = false) else it },
                    releasedByHotkeyEpoch = if (bumpHotkey) cur.releasedByHotkeyEpoch + 1L else cur.releasedByHotkeyEpoch,
                )
            }
        }
        cancelReconcilePoll(); if (notifyMouseFalse) onGrabbedMouseChanged(false); if (isUnplug) reconcileSignal.trySend(Unit)
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true; lease = lease.copy(userGrabRequested = false)
            if (appliedGrabActive || _state.value.captureActive) urgentUngrabPending = true
            hotplugDebounceJob?.cancel(); hotplugDebounceJob = null
        }
        cancelReconcilePoll(); unregisterHostListeners(); clearActiveStateLocally(clearDevices = false); reconcileSignal.close()
    }
    /** Synchronous best-effort ungrab for `AegisViewModel.onCleared()` cleanup executor. */
    fun urgentReleaseBlocking() {
        val (needUngrab, instId) = synchronized(lock) {
            val targetId = appliedGrabInstId ?: lease.desktopInstanceId ?: 0
            val need = (appliedGrabActive || urgentUngrabPending) && (daemon?.isConnected == true)
            appliedGrabActive = false; appliedGrabInstId = null; urgentUngrabPending = false; need to targetId
        }
        if (needUngrab) runCatching { daemon?.setExternalInputGrab(instId, enabled = false) }
    }
    private fun isDeepExit(l: ExternalInputLeaseInput) =
        !l.activityResumed || l.screenOff || !l.desktopTabActive || !l.desktopConnected || !l.daemonConnected || l.desktopInstanceId == null
    private fun evaluateAutoCaptureLocked(hasDevices: Boolean = _state.value.hasExternalDevices) {
        if (!lease.userGrabRequested && autoCaptureEnabled && !autoCaptureSuppressedForVisit && computeShouldGrab(lease.copy(userGrabRequested = true), hasDevices)) {
            lease = lease.copy(userGrabRequested = true); hotkeyHandledSinceLastActive = false
        }
    }
    private fun evaluateLeaseLocked() {
        lease = lease.copy(anyModalDialogOpen = appModalOpen || desktopModalOpen)
        if (!lease.desktopTabActive || !lease.desktopConnected || !lease.daemonConnected || lease.desktopInstanceId == null) autoCaptureSuppressedForVisit = false
        if (isDeepExit(lease) && lease.userGrabRequested) lease = lease.copy(userGrabRequested = false)
        evaluateAutoCaptureLocked()
        _state.update { if (it.userGrabRequested == lease.userGrabRequested) it else it.copy(userGrabRequested = lease.userGrabRequested) }
        reconcileSignal.trySend(Unit)
    }
    private inline fun <T> runRpc(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }

    private suspend fun reconcileOnce() {
        if (closed) return
        val doQuery = synchronized(lock) {
            val run = lease.daemonConnected && (pendingRefreshDevices || (pendingReconcilePoll && (appliedGrabActive || _state.value.captureActive)))
            pendingRefreshDevices = false; pendingReconcilePoll = false; run
        }
        if (doQuery) runRpc { listDevicesRpc() }?.let { applyDaemonStatus(it, fromQuery = true, requestedInstId = null) }
        val (shouldGrab, targetInstId) = synchronized(lock) {
            if (closed || !lease.daemonConnected) { appliedGrabActive = false; appliedGrabInstId = null; urgentUngrabPending = false; return }
            val want = computeShouldGrab(lease, _state.value.hasExternalDevices); val id = lease.desktopInstanceId
            when {
                want && id != null && (!appliedGrabActive || appliedGrabInstId != id) -> true to id
                !want && (appliedGrabActive || urgentUngrabPending) -> false to (appliedGrabInstId ?: id ?: 0)
                else -> return
            }
        }
        val status = runRpc { setGrabRpc(targetInstId, shouldGrab, true, true, null) }
        if (status != null) applyDaemonStatus(status, fromQuery = false, requestedInstId = if (shouldGrab) targetInstId else null)
        else {
            synchronized(lock) {
                appliedGrabActive = false; appliedGrabInstId = null; urgentUngrabPending = false
                if (shouldGrab) { lease = lease.copy(userGrabRequested = false); if (autoCaptureEnabled) autoCaptureSuppressedForVisit = true }
            }
            clearActiveStateLocally(clearDevices = false)
        }
    }

    private fun applyDaemonStatus(status: ExternalInputStatusDto, fromQuery: Boolean, requestedInstId: Int?) {
        var mouseChangedTo: Boolean? = null; var needReconcile = false; var shouldRunPoll = false
        synchronized(lock) {
            if (closed) return
            val mapped = status.devices.map { ExternalInputDeviceInfo(it.path, it.name, it.bus, it.vendorId, it.productId, it.isKeyboard, it.isMouse, it.grabbed) }
            val wasActive = appliedGrabActive || _state.value.captureActive
            appliedGrabActive = status.active; appliedGrabInstId = if (status.active) (status.instanceId ?: requestedInstId) else null
            if (!status.active) urgentUngrabPending = false
            var bumpHotkey = false
            if (fromQuery && wasActive && !status.active && status.releasedByHotkey) {
                if (!hotkeyHandledSinceLastActive) { hotkeyHandledSinceLastActive = true; bumpHotkey = true }
                autoCaptureSuppressedForVisit = true; lease = lease.copy(userGrabRequested = false)
            } else if ((!fromQuery && requestedInstId != null && !status.active) || (fromQuery && wasActive && !status.active && mapped.isEmpty())) {
                lease = lease.copy(userGrabRequested = false); if (!fromQuery && autoCaptureEnabled) autoCaptureSuppressedForVisit = true
            }
            if (status.active) hotkeyHandledSinceLastActive = false
            val bumpHint = status.active && !shownFirstCaptureHint; if (bumpHint) shownFirstCaptureHint = true
            val effMouse = status.active && status.grabbedMouse
            if (effMouse != lastGrabbedMouseNotified) { lastGrabbedMouseNotified = effMouse; mouseChangedTo = effMouse }
            if (fromQuery && mapped.isNotEmpty()) evaluateAutoCaptureLocked(hasDevices = true)
            _state.update { cur ->
                cur.copy(
                    devices = mapped, userGrabRequested = lease.userGrabRequested, captureActive = status.active,
                    grabbedKeyboard = status.active && status.grabbedKeyboard, grabbedMouse = effMouse, grabbedCount = if (status.active) status.grabbedCount else 0,
                    releasedByHotkeyEpoch = if (bumpHotkey) cur.releasedByHotkeyEpoch + 1L else cur.releasedByHotkeyEpoch,
                    firstCaptureHintEpoch = if (bumpHint) cur.firstCaptureHintEpoch + 1L else cur.firstCaptureHintEpoch,
                )
            }
            val targetNow = computeShouldGrab(lease, mapped.isNotEmpty())
            needReconcile = (status.active && (!targetNow || appliedGrabInstId != lease.desktopInstanceId)) || (fromQuery && !status.active && targetNow)
            shouldRunPoll = status.active
        }
        if (shouldRunPoll) ensureReconcilePollRunning() else cancelReconcilePoll()
        mouseChangedTo?.let(onGrabbedMouseChanged); if (needReconcile) reconcileSignal.trySend(Unit)
    }

    private fun clearActiveStateLocally(clearDevices: Boolean) {
        var notifyMouseFalse = false
        synchronized(lock) {
            if (lastGrabbedMouseNotified) { lastGrabbedMouseNotified = false; notifyMouseFalse = true }
            _state.update { cur ->
                cur.copy(
                    devices = if (clearDevices) emptyList() else cur.devices.map { if (it.grabbed) it.copy(grabbed = false) else it },
                    userGrabRequested = lease.userGrabRequested, captureActive = false, grabbedKeyboard = false, grabbedMouse = false, grabbedCount = 0,
                )
            }
        }
        cancelReconcilePoll(); if (notifyMouseFalse) onGrabbedMouseChanged(false)
    }

    private fun ensureReconcilePollRunning() {
        synchronized(lock) {
            if (closed || reconcilePollJob?.isActive == true) return
            reconcilePollJob = scope.launch(reconcilerDispatcher) {
                while (isActive) {
                    delay(reconcilePollMs)
                    val active = synchronized(lock) { if (closed || !(appliedGrabActive || _state.value.captureActive)) return@synchronized false; pendingReconcilePoll = true; true }
                    if (!active) break; reconcileSignal.trySend(Unit)
                }
            }
        }
    }
    private fun cancelReconcilePoll() { synchronized(lock) { reconcilePollJob?.cancel(); reconcilePollJob = null; pendingReconcilePoll = false } }
    private fun scheduleHotplugRefresh() {
        synchronized(lock) {
            if (closed || !lease.daemonConnected) return
            hotplugDebounceJob?.cancel(); hotplugDebounceJob = scope.launch(reconcilerDispatcher) { delay(hotplugDebounceMs); refreshDevices() }
        }
    }
    private fun ensureHostListenersRegistered() {
        val ctx = context ?: return; if (!hostListenersRegistered.compareAndSet(false, true)) return
        runCatching {
            val im = ctx.getSystemService(InputManager::class.java) ?: return@runCatching
            val l = object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(id: Int) = scheduleHotplugRefresh()
                override fun onInputDeviceRemoved(id: Int) = scheduleHotplugRefresh()
                override fun onInputDeviceChanged(id: Int) = scheduleHotplugRefresh()
            }
            im.registerInputDeviceListener(l, Handler(Looper.getMainLooper())); inputManager = im; inputDeviceListener = l
        }
        runCatching {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (i.action == Intent.ACTION_SCREEN_OFF) onScreenStateChanged(true) else if (i.action == Intent.ACTION_SCREEN_ON) onScreenStateChanged(false)
                }
            }
            ContextCompat.registerReceiver(ctx, r, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiver = r
        }
    }
    private fun unregisterHostListeners() {
        if (!hostListenersRegistered.compareAndSet(true, false)) return
        inputDeviceListener?.let { l -> runCatching { inputManager?.unregisterInputDeviceListener(l) } }; inputDeviceListener = null; inputManager = null
        screenReceiver?.let { r -> runCatching { context?.unregisterReceiver(r) } }; screenReceiver = null
    }
}
