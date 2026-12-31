package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.Context
import android.hardware.display.DisplayManager
import android.system.Os
import android.system.OsConstants
import android.view.Display
import android.view.Surface
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AndroidClipMeta
import io.github.beingnoability.aegisbox.core.AndroidToLinuxAction
import io.github.beingnoability.aegisbox.core.AudioBridgeRegistry
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopClipboardSyncEngine
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DisplaySessionCallback
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
import io.github.beingnoability.aegisbox.core.LinuxToAndroidAction
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import io.github.beingnoability.aegisbox.ui.workspace.ViewportTransform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Owns zero-copy AHardwareBuffer desktop surface lifecycle, API 31+ HWC viewport transforms,
 * adaptive 20:9 / 4K RandR hot-resize, and swapchain presentation.
 * Delegates X11 boot/profile switching to [DesktopBootController], serialized FIFO input &
 * clipboard sync to [DesktopInputController], and external DP/AAudio to [DesktopAudioExternalBridge].
 */
class DesktopSessionController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
    private val activeMaintenanceIds: MutableSet<Int>,
    private val hostStorageProvider: () -> HostStorageSnapshot,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val onOpenWorkspaceDesktop: () -> Unit,
    private val onConfigsMutated: () -> Unit,
    private val onRefreshTelemetry: () -> Unit,
    private val onStatusBanner: (UiText) -> Unit,
    private val pageSizeProvider: () -> Long = {
        runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
    },
    private val audioBridges: AudioBridgeRegistry = AudioBridgeRegistry(vault, tokenManager),
) {
    private val _desktopState = MutableStateFlow(buildInitialDesktopState())
    val desktopState: StateFlow<DesktopUiState> = _desktopState.asStateFlow()

    private val clipboardSyncEngine = DesktopClipboardSyncEngine()
    private val _remoteClipboardEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val remoteClipboardEvents: SharedFlow<String> = _remoteClipboardEvents.asSharedFlow()

    private val displayOpLock = Any()
    private val attachGeneration = AtomicLong(0L)

    @Volatile private var displayHandle: Long = 0L
    @Volatile private var displayInstId: Int? = null
    @Volatile private var activeSurface: Surface? = null
    @Volatile private var lastSurfaceViewW: Int = 1280
    @Volatile private var lastSurfaceViewH: Int = 720
    @Volatile private var attachedViewW: Int = 0
    @Volatile private var attachedViewH: Int = 0
    @Volatile private var lastImeVisible: Boolean = false
    @Volatile private var autoFullscreenAppliedForSession: Boolean = false
    @Volatile private var reconfigureJob: Job? = null
    @Volatile private var desktopTestPattern: Boolean = false
    @Volatile private var presenterReconnectAttempts: Int = 0

    private fun buildInitialDesktopState(): DesktopUiState {
        val prefs = runCatching { vault.getVaultSettings() }.getOrNull()
        val aspect = DesktopAspectMode.fromId(prefs?.desktopAspectMode)
        val scale = DesktopDisplayScale.fromId(prefs?.desktopDisplayScale)
        val input = DesktopInputMode.fromId(prefs?.desktopInputMode)
        return DesktopUiState(
            displayRefreshHz = detectDeviceRefreshHz(),
            resolutionPreset = aspect.id,
            aspectMode = aspect.id,
            displayScale = scale.id,
            inputMode = input.id,
            touchpadMode = input == DesktopInputMode.TRACKPAD,
            cutoutSafeArea = prefs?.desktopCutoutSafeArea ?: false,
            desktopDpi = scale.dpi,
            desktopCursorSize = scale.cursorSize,
        )
    }

    private val inputController = DesktopInputController(
        scope = scope,
        displayHandleProvider = { displayHandle },
        desktopStateProvider = { _desktopState.value },
        updateDesktop = ::updateDesktop,
        onStatusBanner = onStatusBanner,
        onManualPasteRecorded = { clipboardSyncEngine.onManualPasteToLinux(it) },
    )

    private val installController = DesktopInstallController(
        daemon, vault, activeMaintenanceIds, hostStorageProvider, ::updateDesktop, onConfigsMutated, onRefreshTelemetry, pageSizeProvider,
    )

    private val bootController = DesktopBootController(
        scope, daemon, vault, installController, { _desktopState.value }, liveStatusesProvider,
        ::updateDesktop, onConfigsMutated, onRefreshTelemetry, onStatusBanner, onOpenWorkspaceDesktop,
        ::reconnectDesktopPresenter, ::maybeAutoEnterFullscreen, { autoFullscreenAppliedForSession = false }, pageSizeProvider,
    )

    private val audioExternalBridge = DesktopAudioExternalBridge(
        app, scope, daemon, audioBridges, { _desktopState.value }, liveStatusesProvider, ::updateDesktop,
        onAttachExternalSurface = { instId, surface, w, h, displayId ->
            val t = DesktopResolutionPolicy.computeScaledResolution(w, h, DesktopAspectMode.AUTO_FIT, DesktopDisplayScale.NATIVE_100, true)
            attachDesktopSurface(instId, surface, t.width, t.height, w, h, displayId = displayId, dpi = t.dpi, cursorSize = t.cursorSize)
        },
        onUpdateSurfaceSize = ::updateDesktopSurfaceSize,
        onDetachSurface = ::detachDesktopSurface,
    )

    private fun updateDesktop(transform: (DesktopUiState) -> DesktopUiState) = _desktopState.update(transform)

    /** Enters fullscreen once per session ONLY when connected, non-external, and pre-warm is READY. */
    private fun maybeAutoEnterFullscreen() {
        val st = _desktopState.value
        if (!autoFullscreenAppliedForSession &&
            st.desktopConnected &&
            st.activeExternalDisplayId == null &&
            st.desktopBootPhase == DesktopBootPhase.READY
        ) {
            autoFullscreenAppliedForSession = true
            updateDesktop { it.copy(desktopFullscreen = true) }
        }
    }

    fun detectDeviceRefreshHz(displayId: Int = Display.DEFAULT_DISPLAY): Int {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        return (disp?.mode?.refreshRate?.roundToInt() ?: 60).coerceIn(60, 144)
    }

    fun refreshDeviceHz(): Int = detectDeviceRefreshHz().also { hz -> updateDesktop { it.copy(displayRefreshHz = hz) } }
    fun setManualLandscapeLocked(locked: Boolean) = updateDesktop { it.withManualLandscapeLocked(locked) }
    fun consumeOrientationRestore(token: Long) = updateDesktop { it.withOrientationRestoreConsumed(token) }
    fun requestOrientationRestore() = updateDesktop { it.withOrientationRestoreRequested() }
    fun setDesktopFullscreen(enabled: Boolean) = updateDesktop { it.withDesktopFullscreen(enabled) }
    fun toggleFpsOverlay() = updateDesktop { it.copy(showFpsOverlay = !it.showFpsOverlay) }

    fun toggleTouchpadMode() {
        val cur = DesktopInputMode.fromId(_desktopState.value.inputMode)
        val next = if (cur == DesktopInputMode.TRACKPAD) DesktopInputMode.DIRECT_TOUCH else DesktopInputMode.TRACKPAD
        updateDesktop { it.copy(inputMode = next.id, touchpadMode = next == DesktopInputMode.TRACKPAD) }
    }

    /**
     * Syncs persisted workstation display & touch settings into [DesktopUiState] and triggers
     * a live 10ms Xlorie RandR hot-resize + swapchain update + `xrdb -merge` when aspect/scale changes.
     */
    fun applyWorkstationPrefs(
        aspectMode: String,
        displayScale: String,
        inputMode: String,
        cutoutSafeArea: Boolean,
        reconfigureIfChanged: Boolean = true,
    ) {
        val mode = DesktopAspectMode.fromId(aspectMode)
        val scale = DesktopDisplayScale.fromId(displayScale)
        val inMode = DesktopInputMode.fromId(inputMode)
        val prev = _desktopState.value
        val geomChanged = prev.aspectMode != mode.id || prev.displayScale != scale.id

        updateDesktop {
            it.copy(
                aspectMode = mode.id,
                displayScale = scale.id,
                resolutionPreset = mode.id,
                inputMode = inMode.id,
                touchpadMode = inMode == DesktopInputMode.TRACKPAD,
                cutoutSafeArea = cutoutSafeArea,
            )
        }

        if (reconfigureIfChanged && geomChanged) {
            reconfigureRunningDesktopForCurrentPolicy(mode, scale)
        }
    }

    fun setDesktopResolutionPreset(presetId: String) {
        val mode = DesktopAspectMode.fromLegacyPresetId(presetId)
        val scale = DesktopDisplayScale.fromId(_desktopState.value.displayScale)
        updateDesktop { it.copy(aspectMode = mode.id, resolutionPreset = mode.id) }
        reconfigureRunningDesktopForCurrentPolicy(mode, scale)
    }

    private fun reconfigureRunningDesktopForCurrentPolicy(
        mode: DesktopAspectMode,
        scale: DesktopDisplayScale,
    ) {
        val st = _desktopState.value
        val instId = st.desktopInstanceId ?: return
        val surf = activeSurface ?: return
        if (!surf.isValid || st.activeExternalDisplayId != null) return
        val target = DesktopResolutionPolicy.computeScaledResolution(lastSurfaceViewW, lastSurfaceViewH, mode, scale, false)
        if (target.width != st.desktopWidth || target.height != st.desktopHeight || target.dpi != st.desktopDpi) {
            reconfigureJob?.cancel()
            updateDesktop { it.copy(viewportState = DesktopViewportState()) }
            attachedViewW = lastSurfaceViewW
            attachedViewH = lastSurfaceViewH
            attachDesktopSurface(
                instId, surf, target.width, target.height, lastSurfaceViewW, lastSurfaceViewH,
                testPattern = desktopTestPattern, dpi = target.dpi, cursorSize = target.cursorSize,
            )
            applyRuntimeDpiCursorAsync(instId, target.dpi, target.cursorSize)
        }
    }

    private fun applyRuntimeDpiCursorAsync(instId: Int, dpi: Int, cursorSize: Int) {
        if (!daemon.isConnected) return
        scope.launch(Dispatchers.IO) {
            if (liveStatusesProvider()[instId]?.xloriePid == null) return@launch
            runCatching {
                daemon.execCommand(instId, false, listOf("/bin/sh", "-c", DesktopProfiles.applyRuntimeDpiCursorScript(dpi, cursorSize)))
            }
        }
    }

    fun updateDesktopViewport(viewport: DesktopViewportState) {
        val st = _desktopState.value
        val vw = lastSurfaceViewW.coerceAtLeast(1)
        val vh = lastSurfaceViewH.coerceAtLeast(1)
        val clamped = ViewportTransform.clampState(viewport, st.desktopWidth, st.desktopHeight, vw, vh)
        updateDesktop { it.copy(viewportState = clamped) }
        applyViewportToNative(displayHandle, st.desktopWidth, st.desktopHeight, vw, vh, clamped)
    }

    private fun applyViewportToNative(handle: Long, desktopW: Int, desktopH: Int, viewW: Int, viewH: Int, viewport: DesktopViewportState) {
        if (handle == 0L || desktopW <= 0 || desktopH <= 0 || viewW <= 0 || viewH <= 0) return
        val r = ViewportTransform.computeHwcViewport(desktopW, desktopH, viewW, viewH, viewport)
        NativeDisplayBridge.nativeUpdateViewport(handle, r.cropL, r.cropT, r.cropR, r.cropB, r.scaleX, r.scaleY, r.posX, r.posY)
    }

    fun attachDesktopSurfaceAdaptive(instId: Int, surface: Surface, viewWidth: Int, viewHeight: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        val st = _desktopState.value
        val isExternal = displayId != Display.DEFAULT_DISPLAY
        val mode = if (isExternal) DesktopAspectMode.AUTO_FIT else DesktopAspectMode.fromId(st.aspectMode)
        val scale = if (isExternal) DesktopDisplayScale.NATIVE_100 else DesktopDisplayScale.fromId(st.displayScale)
        val target = DesktopResolutionPolicy.computeScaledResolution(
            viewWidth, viewHeight, mode, scale, isExternal,
        )
        attachedViewW = viewWidth.coerceAtLeast(1)
        attachedViewH = viewHeight.coerceAtLeast(1)
        updateDesktop { it.copy(viewportState = DesktopViewportState()) }
        attachDesktopSurface(instId, surface, target.width, target.height, viewWidth, viewHeight, displayId = displayId, dpi = target.dpi, cursorSize = target.cursorSize)
    }

    fun attachDesktopSurface(
        instId: Int, surface: Surface, width: Int, height: Int,
        viewWidth: Int = width, viewHeight: Int = height,
        testPattern: Boolean = false, allowCpuFallback: Boolean = false,
        displayId: Int = Display.DEFAULT_DISPLAY,
        dpi: Int = _desktopState.value.desktopDpi,
        cursorSize: Int = _desktopState.value.desktopCursorSize,
    ) {
        attachGeneration.incrementAndGet()
        activeSurface = surface
        lastSurfaceViewW = viewWidth.coerceAtLeast(1)
        lastSurfaceViewH = viewHeight.coerceAtLeast(1)
        desktopTestPattern = testPattern
        if (!allowCpuFallback) presenterReconnectAttempts = 0
        scope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                if (activeSurface !== surface) return@synchronized
                attachDesktopSurfaceLocked(
                    instId, surface, width, height, testPattern, allowCpuFallback, displayId, dpi, cursorSize,
                )
            }
        }
    }

    private fun clampDisplayGeometry(width: Int, height: Int): Pair<Int, Int> {
        var w = width.coerceIn(DesktopResolutionPolicy.MIN_WIDTH, DesktopResolutionPolicy.MAX_WIDTH) and 0xFFFE
        var h = height.coerceIn(DesktopResolutionPolicy.MIN_HEIGHT, DesktopResolutionPolicy.MAX_HEIGHT) and 0xFFFE
        if (w.toLong() * h.toLong() > DesktopResolutionPolicy.MAX_TOTAL_PIXELS) {
            val scale = sqrt(DesktopResolutionPolicy.MAX_TOTAL_PIXELS.toDouble() / (w.toDouble() * h.toDouble()))
            w = (w * scale).toInt().coerceIn(DesktopResolutionPolicy.MIN_WIDTH, DesktopResolutionPolicy.MAX_WIDTH) and 0xFFFE
            h = (h * scale).toInt().coerceIn(DesktopResolutionPolicy.MIN_HEIGHT, DesktopResolutionPolicy.MAX_HEIGHT) and 0xFFFE
        }
        return w to h
    }

    private fun attachDesktopSurfaceLocked(
        instId: Int, surface: Surface, width: Int, height: Int,
        testPattern: Boolean, allowCpuFallback: Boolean,
        displayId: Int = Display.DEFAULT_DISPLAY, dpi: Int = 96, cursorSize: Int = 24,
    ) {
        if (!surface.isValid || activeSurface !== surface) return
        val prevInst = _desktopState.value.desktopInstanceId
        if (prevInst != null && prevInst != instId) autoFullscreenAppliedForSession = false
        detachDesktopSurfaceLocked(resetFullscreen = false)
        if (prevInst != null && prevInst != instId) {
            clipboardSyncEngine.resetSession(keepEnabled = false)
        }
        val savedClipSync = runCatching {
            vault.listConfigs().firstOrNull { it.id == instId }?.clipboardSync == true
        }.getOrDefault(false)
        clipboardSyncEngine.setSyncEnabled(savedClipSync)
        val (targetW, targetH) = clampDisplayGeometry(width, height)
        val safeDpi = dpi.coerceIn(72, 240)
        val safeCursor = cursorSize.coerceIn(16, 64)
        val sockPath = vault.displaySocketPath(instId)
        val token = vault.newSessionToken64()
        val genAtAttach = attachGeneration.get()

        updateDesktop {
            it.copy(
                desktopInstanceId = instId,
                desktopWidth = targetW,
                desktopHeight = targetH,
                desktopDpi = safeDpi,
                desktopCursorSize = safeCursor,
                surfaceViewWidth = lastSurfaceViewW,
                surfaceViewHeight = lastSurfaceViewH,
                desktopStatus = UiText.Res(R.string.desktop_status_allocating, targetW, targetH),
            )
        }

        val cb = object : DisplaySessionCallback {
            override fun onGpuStatus(trackId: Int, hasDmabuf: Boolean, gpuName: String) {
                presenterReconnectAttempts = 0
                val label = UiMessageMapper.gpuTrackLabel(trackId)
                if (trackId == 3 && !allowCpuFallback) {
                    val surf = activeSurface
                    if (surf != null && surf.isValid) {
                        attachDesktopSurface(
                            instId, surf, targetW, targetH, lastSurfaceViewW, lastSurfaceViewH,
                            testPattern = testPattern, allowCpuFallback = true, displayId = displayId,
                            dpi = safeDpi, cursorSize = safeCursor,
                        )
                        return
                    }
                }
                val shouldResyncAndroidClip = clipboardSyncEngine.onPresenterReconnected()
                updateDesktop {
                    it.copy(
                        desktopConnected = true,
                        gpuTrackLabel = label,
                        gpuName = gpuName,
                        desktopStatus = UiText.Res(R.string.desktop_status_connected, label, gpuName, targetW, targetH),
                        clipboardResyncEpoch = if (shouldResyncAndroidClip) it.clipboardResyncEpoch + 1L else it.clipboardResyncEpoch,
                    )
                }
                inputController.enqueueClipboardSyncState { clipboardSyncEngine.isActive() }
                if (displayId == Display.DEFAULT_DISPLAY) maybeAutoEnterFullscreen()
            }

            override fun onRemoteClipboardChanged(utf8Bytes: ByteArray) {
                when (val act = clipboardSyncEngine.onRemoteLinuxClipboard(utf8Bytes)) {
                    is LinuxToAndroidAction.WriteToAndroid -> {
                        _remoteClipboardEvents.tryEmit(act.text)
                    }
                    LinuxToAndroidAction.Skip -> Unit
                }
            }

            override fun onFrameStats(fps: Int, totalFrames: Int) {
                updateDesktop {
                    it.copy(desktopConnected = fps > 0 || totalFrames > 0, desktopFps = fps, desktopTotalFrames = totalFrames)
                }
            }

            override fun onError(message: String) {
                val status = if (message == "PRESENTER_DISCONNECTED") {
                    UiText.Res(R.string.desktop_status_reconnecting)
                } else {
                    UiText.Res(R.string.desktop_status_error, message)
                }
                updateDesktop { it.copy(desktopConnected = false, desktopFps = 0, desktopStatus = status) }
                if (message == "PRESENTER_DISCONNECTED" && displayInstId == instId && presenterReconnectAttempts < 3) {
                    val attempt = ++presenterReconnectAttempts
                    val surf = activeSurface
                    if (surf != null && surf.isValid) {
                        scope.launch(Dispatchers.IO) {
                            delay(350L * attempt)
                            if (attachGeneration.get() == genAtAttach &&
                                displayInstId == instId && surf.isValid && daemon.isConnected
                            ) {
                                synchronized(displayOpLock) {
                                    if (attachGeneration.get() != genAtAttach) return@synchronized
                                    attachDesktopSurfaceLocked(
                                        instId, surf, targetW, targetH, testPattern, allowCpuFallback,
                                        displayId, safeDpi, safeCursor,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val handle = NativeDisplayBridge.nativeCreateSession(
            surface, sockPath, token, targetW, targetH,
            lastSurfaceViewW.coerceAtLeast(1), lastSurfaceViewH.coerceAtLeast(1), allowCpuFallback, cb,
        )
        if (handle == 0L) {
            updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_swapchain_failed)) }
            return
        }
        displayHandle = handle
        displayInstId = instId
        applyViewportToNative(
            handle, targetW, targetH, lastSurfaceViewW, lastSurfaceViewH, _desktopState.value.viewportState,
        )
        try {
            val hz = detectDeviceRefreshHz(displayId)
            updateDesktop { it.copy(displayRefreshHz = hz) }
            daemon.launchPresenter(instId, sockPath, targetW, targetH, token, testPattern, hz, safeDpi)
        } catch (e: Exception) {
            detachDesktopSurfaceLocked(resetFullscreen = false)
            updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_presenter_failed, e.message.orEmpty())) }
        }
    }

    fun updateDesktopSurfaceSize(viewWidth: Int, viewHeight: Int, imeVisible: Boolean = false) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        lastSurfaceViewW = viewWidth
        lastSurfaceViewH = viewHeight
        lastImeVisible = imeVisible
        val cur = _desktopState.value
        val clampedVp = ViewportTransform.clampState(cur.viewportState, cur.desktopWidth, cur.desktopHeight, viewWidth, viewHeight)
        updateDesktop { it.copy(surfaceViewWidth = viewWidth, surfaceViewHeight = viewHeight, viewportState = clampedVp) }
        val h = displayHandle
        if (h != 0L) {
            NativeDisplayBridge.nativeUpdateSurfaceSize(h, viewWidth, viewHeight)
            applyViewportToNative(h, cur.desktopWidth, cur.desktopHeight, viewWidth, viewHeight, clampedVp)
        }

        if (cur.activeExternalDisplayId != null) return
        val mode = DesktopAspectMode.fromId(cur.aspectMode)
        val scale = DesktopDisplayScale.fromId(cur.displayScale)
        if (!DesktopResolutionPolicy.shouldReconfigureForViewportChange(attachedViewW, attachedViewH, viewWidth, viewHeight, mode, scale, false, imeVisible)) return
        val instId = cur.desktopInstanceId ?: return
        reconfigureJob?.cancel()
        reconfigureJob = scope.launch(Dispatchers.IO) {
            delay(DesktopResolutionPolicy.RECONFIGURE_DEBOUNCE_MS)
            if (lastImeVisible) return@launch
            val surf = activeSurface ?: return@launch
            val stNow = _desktopState.value
            if (!surf.isValid || stNow.activeExternalDisplayId != null) return@launch
            val newTarget = DesktopResolutionPolicy.computeScaledResolution(
                lastSurfaceViewW, lastSurfaceViewH, DesktopAspectMode.fromId(stNow.aspectMode), DesktopDisplayScale.fromId(stNow.displayScale), false,
            )
            if (newTarget.width == stNow.desktopWidth && newTarget.height == stNow.desktopHeight && newTarget.dpi == stNow.desktopDpi) return@launch
            attachedViewW = lastSurfaceViewW
            attachedViewH = lastSurfaceViewH
            updateDesktop { it.copy(viewportState = DesktopViewportState()) }
            synchronized(displayOpLock) {
                attachDesktopSurfaceLocked(instId, surf, newTarget.width, newTarget.height, desktopTestPattern, false, Display.DEFAULT_DISPLAY, newTarget.dpi, newTarget.cursorSize)
            }
            applyRuntimeDpiCursorAsync(instId, newTarget.dpi, newTarget.cursorSize)
        }
    }

    fun reconnectDesktopPresenter() {
        val st = _desktopState.value
        val instId = st.desktopInstanceId
            ?: liveStatusesProvider().values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        val surf = activeSurface ?: return
        if (!surf.isValid) return
        presenterReconnectAttempts = 0
        attachDesktopSurface(
            instId, surf, st.desktopWidth, st.desktopHeight, lastSurfaceViewW, lastSurfaceViewH,
            testPattern = desktopTestPattern, displayId = st.activeExternalDisplayId ?: Display.DEFAULT_DISPLAY,
            dpi = st.desktopDpi, cursorSize = st.desktopCursorSize,
        )
    }

    fun detachDesktopSurface(expectedSurface: Surface? = null) {
        if (expectedSurface != null && activeSurface !== expectedSurface) return
        val genAtDetach = attachGeneration.get()
        if (expectedSurface == null) {
            reconfigureJob?.cancel(); reconfigureJob = null
            activeSurface = null; attachedViewW = 0; attachedViewH = 0
        }
        scope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                if (expectedSurface != null) {
                    if (activeSurface !== expectedSurface) return@synchronized
                    reconfigureJob?.cancel(); reconfigureJob = null
                    activeSurface = null; attachedViewW = 0; attachedViewH = 0
                } else if (attachGeneration.get() != genAtDetach) {
                    return@synchronized
                }
                autoFullscreenAppliedForSession = false
                detachDesktopSurfaceLocked(resetFullscreen = true)
            }
        }
    }

    fun detachDesktopSurfaceSync() {
        attachGeneration.incrementAndGet()
        reconfigureJob?.cancel(); reconfigureJob = null
        bootController.cancelBootJob()
        activeSurface = null
        audioExternalBridge.clearExternalSurfaceRef()
        attachedViewW = 0; attachedViewH = 0
        autoFullscreenAppliedForSession = false
        clipboardSyncEngine.resetSession(keepEnabled = false)
        synchronized(displayOpLock) {
            detachDesktopSurfaceLocked(resetFullscreen = true)
            updateDesktop {
                it.copy(
                    desktopInstanceId = null,
                    x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.IDLE,
                    desktopBootError = null,
                    viewportState = DesktopViewportState(),
                )
            }
        }
    }

    private fun detachDesktopSurfaceLocked(resetFullscreen: Boolean = true) {
        val h = displayHandle
        val id = displayInstId
        displayHandle = 0L
        displayInstId = null
        if (id != null) runCatching { daemon.stopPresenter(id) }
        if (h != 0L) NativeDisplayBridge.nativeDestroySession(h)
        updateDesktop {
            it.copy(
                desktopConnected = false,
                desktopFps = 0,
                desktopFullscreen = if (resetFullscreen) false else it.desktopFullscreen,
            )
        }
    }

    // Serialized FIFO input & clipboard delegates
    fun sendPointerAbsolute(x: Int, y: Int) = inputController.sendPointerAbsolute(x, y)
    fun sendPointerRelative(dx: Float, dy: Float) = inputController.sendPointerRelative(dx, dy)
    fun sendPointerMoveExact(dx: Float, dy: Float) = inputController.sendPointerMoveExact(dx, dy)
    fun sendPointerButton(button: Int, pressed: Boolean) = inputController.sendPointerButton(button, pressed)
    fun sendPointerClick(button: Int) = inputController.sendPointerClick(button)
    fun sendAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) = inputController.sendAtomicChord(modifierKeySyms, mainKeySym)
    fun sendAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) = inputController.sendAtomicPointerClick(modifierKeySyms, button)
    fun sendAtomicScroll(modifierKeySyms: List<Int>, button: Int) = inputController.sendAtomicScroll(modifierKeySyms, button)
    fun sendX11KeySym(keysym: Int, pressed: Boolean) = inputController.sendX11KeySym(keysym, pressed)
    fun tapX11KeySym(keysym: Int) = inputController.tapX11KeySym(keysym)
    fun tapX11Chord(modifierKeySym: Int, keySym: Int) = inputController.tapX11Chord(modifierKeySym, keySym)
    fun sendDesktopText(text: String) = inputController.sendDesktopText(text)
    fun syncDesktopClipboard(text: String): Boolean = inputController.syncDesktopClipboard(text)
    fun pasteClipboardToDesktop(text: String) = inputController.pasteClipboardToDesktop(text)

    fun setClipboardSyncPreference(enabled: Boolean) {
        clipboardSyncEngine.setSyncEnabled(enabled)
        inputController.enqueueClipboardSyncState { clipboardSyncEngine.isActive() }
    }

    fun onDesktopClipboardFocusChanged(focused: Boolean) {
        clipboardSyncEngine.setDesktopFocused(focused)
        inputController.enqueueClipboardSyncState { clipboardSyncEngine.isActive() }
    }

    fun onAndroidClipboardInspect(
        timestampMs: Long,
        isSensitive: Boolean,
        isText: Boolean,
        isAegisOrigin: Boolean,
        readText: () -> String?,
    ) {
        val meta = AndroidClipMeta(timestampMs, isSensitive, isText, isAegisOrigin)
        when (val act = clipboardSyncEngine.onAndroidClipboardEvent(meta, readText)) {
            is AndroidToLinuxAction.PushToLinux -> {
                scope.launch(Dispatchers.IO) { inputController.syncDesktopClipboard(act.text) }
            }
            AndroidToLinuxAction.Skip -> Unit
        }
    }

    fun onAndroidClipboardWritten(timestampMs: Long) = clipboardSyncEngine.recordAndroidClipWritten(timestampMs)

    // Boot, profile switch & GPU smoke delegates
    fun openDesktopTab(instId: Int) = bootController.openDesktopTab(instId)
    fun launchRealX11Desktop(instId: Int, overrideProfileId: String? = null) = bootController.launchRealX11Desktop(instId, overrideProfileId)
    fun probeDesktopEnvironments(instId: Int) = bootController.probeDesktopEnvironments(instId)
    fun setDefaultDesktopProfileOnly(cfg: InstanceConfig, profileId: String) = bootController.setDefaultDesktopProfileOnly(cfg, profileId)
    fun installOrSwitchDesktopProfile(
        cfg: InstanceConfig,
        profileId: String,
        openDesktopAfter: Boolean,
        startInstanceSync: suspend (InstanceConfig) -> Boolean,
        onDesktopOpened: () -> Unit = {},
    ) = bootController.installOrSwitchDesktopProfile(cfg, profileId, openDesktopAfter, startInstanceSync, onDesktopOpened)
    fun cancelDesktopInstall(instId: Int) = bootController.cancelDesktopInstall(instId)
    fun fallbackDesktopToOpenbox(instId: Int) = bootController.fallbackDesktopToOpenbox(instId)
    fun openRawX11Display(instId: Int) = bootController.openRawX11Display(instId)
    fun launch3dGpuDemo(instId: Int) = bootController.launch3dGpuDemo(instId)

    // External monitor & AAudio bridge delegates
    fun toggleExternalMonitor(activityContext: Context, displayId: Int) = audioExternalBridge.toggleExternalMonitor(activityContext, displayId)
    fun ensureAudioBridgeForInstance(instId: Int): String = audioExternalBridge.ensureAudioBridgeForInstance(instId)
    fun startAudioBridgeForInstance(instId: Int): String = audioExternalBridge.startAudioBridgeForInstance(instId)
    fun stopAudioBridgeForInstance(instId: Int) {
        installController.cancelInstall(instId)
        installController.clearInstanceCache(instId)
        bootController.clearBootedInstance(instId)
        audioExternalBridge.stopAudioBridgeForInstance(instId)
    }
    fun clearUiSessionState() {
        installController.cancelAllInstalls()
        bootController.clearAllBootedInstances()
    }
    fun stopAllAudioBridges() {
        clearUiSessionState()
        audioExternalBridge.stopAllAudioBridges()
    }
    fun stopWatchingExternalDisplays() = audioExternalBridge.stopWatchingExternalDisplays()
    fun clearActiveSurfaceRef() { activeSurface = null }
    fun testContainerAudio(instId: Int) = audioExternalBridge.testContainerAudio(instId)
}
