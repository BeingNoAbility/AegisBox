package com.aegisbox.app.ui

import android.app.Application
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import com.aegisbox.app.R
import com.aegisbox.app.core.DaemonGateway
import com.aegisbox.app.core.DisplaySessionCallback
import com.aegisbox.app.core.ExternalDisplayManager
import com.aegisbox.app.core.GuestScripts
import com.aegisbox.app.core.KeystoreTokenManager
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.NativeAudioBridge
import com.aegisbox.app.core.NativeDisplayBridge
import com.aegisbox.app.core.TokenDeriver
import com.aegisbox.app.core.VaultStore
import com.aegisbox.app.ui.workspace.DesktopResolutionPolicy
import com.aegisbox.app.ui.workspace.DesktopResolutionPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Owns zero-copy AHardwareBuffer desktop presentation, headless `Xlorie` desktop bootstrap,
 * 3D GPU smoke test, pointer/keyboard input forwarding, USB-C DP external monitors, and
 * low-latency per-instance AAudio bridge handles.
 */
class DesktopSessionController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val onOpenWorkspaceDesktop: () -> Unit,
) {
    private val _desktopState = MutableStateFlow(DesktopUiState(displayRefreshHz = detectDeviceRefreshHz()))
    val desktopState: StateFlow<DesktopUiState> = _desktopState.asStateFlow()

    private val externalDisplayMgr = ExternalDisplayManager(app)
    private val audioHandles = ConcurrentHashMap<Int, Pair<Long, String>>() // instId -> (nativeHandle, token)
    private val displayOpLock = Any()

    @Volatile
    private var displayHandle: Long = 0L

    @Volatile
    private var displayInstId: Int? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var activeExternalSurface: Surface? = null

    private val attachGeneration = AtomicLong(0L)

    @Volatile
    private var lastSurfaceViewW: Int = 1280

    @Volatile
    private var lastSurfaceViewH: Int = 720

    @Volatile
    private var attachedViewW: Int = 0

    @Volatile
    private var attachedViewH: Int = 0

    @Volatile
    private var autoFullscreenAppliedForSession: Boolean = false

    @Volatile
    private var reconfigureJob: Job? = null

    @Volatile
    private var desktopTestPattern: Boolean = false

    @Volatile
    private var presenterReconnectAttempts: Int = 0

    init {
        externalDisplayMgr.startWatching()
        scope.launch {
            externalDisplayMgr.monitors.collect { mons ->
                val activeExtId = _desktopState.value.activeExternalDisplayId
                if (activeExtId != null && mons.none { it.displayId == activeExtId }) {
                    val extSurf = activeExternalSurface
                    activeExternalSurface = null
                    externalDisplayMgr.dismiss()
                    if (extSurf != null) {
                        detachDesktopSurface(expectedSurface = extSurf)
                    } else {
                        detachDesktopSurface()
                    }
                    updateDesktop {
                        it.copy(
                            externalMonitors = mons,
                            activeExternalDisplayId = null,
                            touchpadMode = false,
                            desktopStatus = UiText.Res(R.string.desktop_status_ext_disconnected),
                        )
                    }
                } else {
                    updateDesktop { it.copy(externalMonitors = mons) }
                }
            }
        }
    }

    private fun updateDesktop(transform: (DesktopUiState) -> DesktopUiState) {
        _desktopState.update(transform)
    }

    fun detectDeviceRefreshHz(displayId: Int = Display.DEFAULT_DISPLAY): Int {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val hz = disp?.mode?.refreshRate?.roundToInt() ?: 60
        return hz.coerceIn(60, 144)
    }

    fun refreshDeviceHz(): Int {
        val hz = detectDeviceRefreshHz()
        updateDesktop { it.copy(displayRefreshHz = hz) }
        return hz
    }

    fun setDesktopFullscreen(enabled: Boolean) {
        updateDesktop { it.copy(desktopFullscreen = enabled) }
    }

    fun toggleFpsOverlay() {
        updateDesktop { it.copy(showFpsOverlay = !it.showFpsOverlay) }
    }

    fun setDesktopResolutionPreset(presetId: String) {
        val preset = DesktopResolutionPreset.fromId(presetId)
        updateDesktop { it.copy(resolutionPreset = preset.id) }
        val st = _desktopState.value
        val instId = st.desktopInstanceId ?: return
        val surf = activeSurface ?: return
        if (!surf.isValid || st.activeExternalDisplayId != null) return
        val target = DesktopResolutionPolicy.computeAdaptiveSize(lastSurfaceViewW, lastSurfaceViewH, preset)
        if (target.width != st.desktopWidth || target.height != st.desktopHeight) {
            reconfigureJob?.cancel()
            attachDesktopSurface(
                instId = instId,
                surface = surf,
                width = target.width,
                height = target.height,
                viewWidth = lastSurfaceViewW,
                viewHeight = lastSurfaceViewH,
                testPattern = desktopTestPattern,
                allowCpuFallback = false,
                displayId = Display.DEFAULT_DISPLAY,
            )
        }
    }

    fun attachDesktopSurfaceAdaptive(
        instId: Int,
        surface: Surface,
        viewWidth: Int,
        viewHeight: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        val preset = DesktopResolutionPreset.fromId(_desktopState.value.resolutionPreset)
        val size = DesktopResolutionPolicy.computeAdaptiveSize(viewWidth, viewHeight, preset)
        attachedViewW = viewWidth.coerceAtLeast(1)
        attachedViewH = viewHeight.coerceAtLeast(1)
        attachDesktopSurface(
            instId = instId,
            surface = surface,
            width = size.width,
            height = size.height,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            testPattern = false,
            allowCpuFallback = false,
            displayId = displayId,
        )
    }

    fun openDesktopTab(instId: Int) {
        onOpenWorkspaceDesktop()
        val live = liveStatusesProvider()[instId]
        val cur = _desktopState.value
        val alreadyRunning = live?.xloriePid != null ||
            (cur.desktopInstanceId == instId && (cur.desktopConnected || cur.x11Booting))
        if (cur.desktopInstanceId != instId) {
            autoFullscreenAppliedForSession = false
        }
        updateDesktop {
            it.copy(
                desktopInstanceId = instId,
                desktopStatus = if (alreadyRunning) it.desktopStatus
                else UiText.Res(R.string.desktop_status_starting),
            )
        }
        if (!alreadyRunning && daemon.isConnected) {
            launchRealX11Desktop(instId)
        }
    }

    fun attachDesktopSurface(
        instId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        viewWidth: Int = width,
        viewHeight: Int = height,
        testPattern: Boolean = false,
        allowCpuFallback: Boolean = false,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        attachGeneration.incrementAndGet()
        activeSurface = surface
        lastSurfaceViewW = viewWidth.coerceAtLeast(1)
        lastSurfaceViewH = viewHeight.coerceAtLeast(1)
        desktopTestPattern = testPattern
        if (!allowCpuFallback) {
            presenterReconnectAttempts = 0
        }
        scope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                if (activeSurface !== surface) return@synchronized
                attachDesktopSurfaceLocked(
                    instId = instId,
                    surface = surface,
                    width = width,
                    height = height,
                    testPattern = testPattern,
                    allowCpuFallback = allowCpuFallback,
                    displayId = displayId,
                )
            }
        }
    }

    private fun attachDesktopSurfaceLocked(
        instId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        testPattern: Boolean,
        allowCpuFallback: Boolean,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (!surface.isValid || activeSurface !== surface) return
        val prevInst = _desktopState.value.desktopInstanceId
        if (prevInst != null && prevInst != instId) {
            autoFullscreenAppliedForSession = false
        }
        detachDesktopSurfaceLocked(resetFullscreen = false)
        val targetW = width.coerceIn(640, 1920) and 0xFFFE
        val targetH = height.coerceIn(360, 1200) and 0xFFFE
        val sockPath = vault.displaySocketPath(instId)
        val token = vault.newSessionToken64()

        updateDesktop {
            it.copy(
                desktopInstanceId = instId,
                desktopWidth = targetW,
                desktopHeight = targetH,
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
                            instId = instId,
                            surface = surf,
                            width = targetW,
                            height = targetH,
                            viewWidth = lastSurfaceViewW,
                            viewHeight = lastSurfaceViewH,
                            testPattern = testPattern,
                            allowCpuFallback = true,
                            displayId = displayId,
                        )
                        return
                    }
                }
                val shouldAutoFs = !autoFullscreenAppliedForSession &&
                    displayId == Display.DEFAULT_DISPLAY &&
                    _desktopState.value.activeExternalDisplayId == null
                if (shouldAutoFs) autoFullscreenAppliedForSession = true
                updateDesktop {
                    it.copy(
                        desktopConnected = true,
                        desktopFullscreen = if (shouldAutoFs) true else it.desktopFullscreen,
                        gpuTrackLabel = label,
                        gpuName = gpuName,
                        desktopStatus = UiText.Res(R.string.desktop_status_connected, label, gpuName, targetW, targetH),
                    )
                }
            }

            override fun onFrameStats(fps: Int, totalFrames: Int) {
                updateDesktop {
                    it.copy(
                        desktopConnected = fps > 0 || totalFrames > 0,
                        desktopFps = fps,
                        desktopTotalFrames = totalFrames,
                    )
                }
            }

            override fun onError(message: String) {
                updateDesktop {
                    it.copy(
                        desktopConnected = false,
                        desktopFps = 0,
                        desktopStatus = if (message == "PRESENTER_DISCONNECTED") {
                            UiText.Res(R.string.desktop_status_reconnecting)
                        } else {
                            UiText.Res(R.string.desktop_status_error, message)
                        },
                    )
                }
                if (message == "PRESENTER_DISCONNECTED" && displayInstId == instId && presenterReconnectAttempts < 3) {
                    val attempt = ++presenterReconnectAttempts
                    val surf = activeSurface
                    if (surf != null && surf.isValid) {
                        scope.launch(Dispatchers.IO) {
                            Thread.sleep(350L * attempt)
                            if (displayInstId == instId && surf.isValid && daemon.isConnected) {
                                synchronized(displayOpLock) {
                                    attachDesktopSurfaceLocked(
                                        instId = instId,
                                        surface = surf,
                                        width = targetW,
                                        height = targetH,
                                        testPattern = testPattern,
                                        allowCpuFallback = allowCpuFallback,
                                        displayId = displayId,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val handle = NativeDisplayBridge.nativeCreateSession(
            surface,
            sockPath,
            token,
            targetW,
            targetH,
            lastSurfaceViewW.coerceAtLeast(1),
            lastSurfaceViewH.coerceAtLeast(1),
            allowCpuFallback,
            cb,
        )
        if (handle == 0L) {
            updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_swapchain_failed)) }
            return
        }
        displayHandle = handle
        displayInstId = instId

        try {
            val hz = detectDeviceRefreshHz(displayId)
            updateDesktop { it.copy(displayRefreshHz = hz) }
            daemon.launchPresenter(instId, sockPath, targetW, targetH, token, testPattern, hz)
        } catch (e: Exception) {
            detachDesktopSurfaceLocked(resetFullscreen = false)
            updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_presenter_failed, e.message.orEmpty())) }
        }
    }

    fun updateDesktopSurfaceSize(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        lastSurfaceViewW = viewWidth
        lastSurfaceViewH = viewHeight
        val h = displayHandle
        if (h != 0L) NativeDisplayBridge.nativeUpdateSurfaceSize(h, viewWidth, viewHeight)

        val st = _desktopState.value
        if (st.activeExternalDisplayId != null) return
        val preset = DesktopResolutionPreset.fromId(st.resolutionPreset)
        if (!DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                prevViewW = attachedViewW,
                prevViewH = attachedViewH,
                newViewW = viewWidth,
                newViewH = viewHeight,
                preset = preset,
            )
        ) {
            return
        }
        val instId = st.desktopInstanceId ?: return
        reconfigureJob?.cancel()
        reconfigureJob = scope.launch(Dispatchers.IO) {
            delay(DesktopResolutionPolicy.RECONFIGURE_DEBOUNCE_MS)
            val surf = activeSurface ?: return@launch
            if (!surf.isValid || _desktopState.value.activeExternalDisplayId != null) return@launch
            val curPreset = DesktopResolutionPreset.fromId(_desktopState.value.resolutionPreset)
            val newSize = DesktopResolutionPolicy.computeAdaptiveSize(lastSurfaceViewW, lastSurfaceViewH, curPreset)
            if (newSize.width == _desktopState.value.desktopWidth && newSize.height == _desktopState.value.desktopHeight) {
                return@launch
            }
            attachedViewW = lastSurfaceViewW
            attachedViewH = lastSurfaceViewH
            synchronized(displayOpLock) {
                attachDesktopSurfaceLocked(
                    instId = instId,
                    surface = surf,
                    width = newSize.width,
                    height = newSize.height,
                    testPattern = desktopTestPattern,
                    allowCpuFallback = false,
                    displayId = Display.DEFAULT_DISPLAY,
                )
            }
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
            instId = instId,
            surface = surf,
            width = st.desktopWidth,
            height = st.desktopHeight,
            viewWidth = lastSurfaceViewW,
            viewHeight = lastSurfaceViewH,
            testPattern = desktopTestPattern,
            allowCpuFallback = false,
            displayId = st.activeExternalDisplayId ?: Display.DEFAULT_DISPLAY,
        )
    }

    fun detachDesktopSurface(expectedSurface: Surface? = null) {
        if (expectedSurface != null && activeSurface !== expectedSurface) return
        val genAtDetach = attachGeneration.get()
        if (expectedSurface == null) {
            reconfigureJob?.cancel()
            reconfigureJob = null
            activeSurface = null
            attachedViewW = 0
            attachedViewH = 0
        }
        scope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                if (expectedSurface != null) {
                    if (activeSurface !== expectedSurface) return@synchronized
                    reconfigureJob?.cancel()
                    reconfigureJob = null
                    activeSurface = null
                    attachedViewW = 0
                    attachedViewH = 0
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
        reconfigureJob?.cancel()
        reconfigureJob = null
        activeSurface = null
        activeExternalSurface = null
        attachedViewW = 0
        attachedViewH = 0
        autoFullscreenAppliedForSession = false
        synchronized(displayOpLock) { detachDesktopSurfaceLocked(resetFullscreen = true) }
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

    fun toggleTouchpadMode() = updateDesktop { it.copy(touchpadMode = !it.touchpadMode) }

    fun sendPointerAbsolute(x: Int, y: Int) {
        val st = _desktopState.value
        val cx = x.coerceIn(0, st.desktopWidth - 1)
        val cy = y.coerceIn(0, st.desktopHeight - 1)
        updateDesktop { it.copy(pointerX = cx, pointerY = cy) }
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendPointerMove(handle, cx, cy)
    }

    fun sendPointerRelative(dx: Float, dy: Float) {
        val st = _desktopState.value
        val nx = (st.pointerX + (dx * 1.4f).toInt()).coerceIn(0, st.desktopWidth - 1)
        val ny = (st.pointerY + (dy * 1.4f).toInt()).coerceIn(0, st.desktopHeight - 1)
        sendPointerAbsolute(nx, ny)
    }

    fun sendPointerButton(button: Int, pressed: Boolean) {
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendPointerButton(handle, button, pressed)
    }

    fun sendPointerClick(button: Int) {
        scope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendPointerButton(handle, button, true)
                Thread.sleep(25)
                NativeDisplayBridge.nativeSendPointerButton(handle, button, false)
            }
        }
    }

    fun sendX11KeySym(keysym: Int, pressed: Boolean) {
        val handle = displayHandle
        if (handle != 0L) NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, pressed, true)
    }

    fun tapX11KeySym(keysym: Int) {
        scope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, true, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keysym, false, true)
            }
        }
    }

    fun tapX11Chord(modifierKeySym: Int, keySym: Int) {
        scope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle != 0L) {
                NativeDisplayBridge.nativeSendKeyEvent(handle, modifierKeySym, true, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keySym, true, true)
                Thread.sleep(25)
                NativeDisplayBridge.nativeSendKeyEvent(handle, keySym, false, true)
                Thread.sleep(20)
                NativeDisplayBridge.nativeSendKeyEvent(handle, modifierKeySym, false, true)
            }
        }
    }

    fun sendDesktopText(text: String) {
        scope.launch(Dispatchers.IO) {
            val handle = displayHandle
            if (handle == 0L) return@launch
            for (cp in text.codePoints().toArray()) {
                val sym = NativeDisplayBridge.codePointToX11KeySym(cp) ?: continue
                NativeDisplayBridge.nativeSendKeyEvent(handle, sym, true, true)
                Thread.sleep(10)
                NativeDisplayBridge.nativeSendKeyEvent(handle, sym, false, true)
                Thread.sleep(10)
            }
        }
    }

    fun launchRealX11Desktop(instId: Int) {
        scope.launch(Dispatchers.IO) {
            val st = _desktopState.value
            updateDesktop {
                it.copy(
                    x11Booting = true,
                    desktopStatus = UiText.Res(R.string.desktop_status_x11_booting),
                )
            }
            try {
                val ins = daemon.execCommand(instId, true, listOf("/bin/sh", "-c", GuestScripts.installX11DesktopScript()))
                if (ins.exitCode != 0) {
                    updateDesktop {
                        it.copy(
                            x11Booting = false,
                            desktopStatus = UiText.Res(
                                R.string.desktop_status_x11_install_failed,
                                ins.exitCode,
                                (ins.stderr + ins.stdout).take(140),
                            ),
                        )
                    }
                    return@launch
                }
                val res = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.startX11DesktopScript()))
                updateDesktop {
                    it.copy(
                        x11Booting = false,
                        desktopStatus = if (res.stdout.contains("X11_DESKTOP_LAUNCHED")) {
                            UiText.Res(
                                R.string.desktop_status_live,
                                st.desktopWidth,
                                st.desktopHeight,
                                it.displayRefreshHz,
                                it.gpuTrackLabel,
                            )
                        } else {
                            UiText.Res(R.string.desktop_status_x11_output, (res.stdout + res.stderr).take(120))
                        },
                    )
                }
            } catch (e: Exception) {
                updateDesktop {
                    it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_x11_error, e.message.orEmpty()))
                }
            }
        }
    }

    fun launch3dGpuDemo(instId: Int) {
        scope.launch(Dispatchers.IO) {
            updateDesktop { it.copy(x11Booting = true, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_boot)) }
            try {
                val ins = daemon.execCommand(instId, true, listOf("/bin/sh", "-c", GuestScripts.install3dGpuDemoScript()))
                if (ins.exitCode != 0) {
                    updateDesktop {
                        it.copy(
                            x11Booting = false,
                            desktopStatus = UiText.Res(
                                R.string.desktop_status_gpu_demo_install_failed,
                                ins.exitCode,
                                (ins.stderr + ins.stdout).take(120),
                            ),
                        )
                    }
                    return@launch
                }
                val res = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.run3dGpuDemoScript()))
                val glLine = res.stdout.lines().firstOrNull { it.startsWith("GLINFO=") }
                    ?.removePrefix("GLINFO=")
                    ?.trim()
                    ?.take(140)
                    ?: (res.stdout + res.stderr).take(120)
                updateDesktop { it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_result, glLine)) }
            } catch (e: Exception) {
                updateDesktop {
                    it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_error, e.message.orEmpty()))
                }
            }
        }
    }

    fun toggleExternalMonitor(activityContext: Context, displayId: Int) {
        val instId = _desktopState.value.desktopInstanceId
            ?: liveStatusesProvider().values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        if (_desktopState.value.activeExternalDisplayId == displayId) {
            val extSurf = activeExternalSurface
            activeExternalSurface = null
            externalDisplayMgr.dismiss()
            if (extSurf != null) detachDesktopSurface(expectedSurface = extSurf)
            updateDesktop { it.copy(activeExternalDisplayId = null, touchpadMode = false) }
        } else {
            val ok = externalDisplayMgr.showOnDisplay(
                activityContext = activityContext,
                displayId = displayId,
                onSurfaceReady = { surface, w, h ->
                    activeExternalSurface = surface
                    attachDesktopSurface(instId, surface, w, h, w, h, displayId = displayId)
                },
                onSurfaceSizeChanged = { w, h -> updateDesktopSurfaceSize(w, h) },
                onSurfaceDestroyed = {
                    val s = activeExternalSurface
                    activeExternalSurface = null
                    detachDesktopSurface(expectedSurface = s)
                },
            )
            if (ok) {
                updateDesktop {
                    it.copy(
                        activeExternalDisplayId = displayId,
                        desktopFullscreen = false,
                        touchpadMode = true,
                        desktopStatus = UiText.Res(R.string.desktop_status_ext_projecting, displayId),
                    )
                }
            }
        }
    }

    /* ==================== Low-Latency AAudio Bridge ==================== */

    fun ensureAudioBridgeForInstance(instId: Int): String {
        audioHandles[instId]?.let { return it.second }
        return startAudioBridgeForInstance(instId)
    }

    fun startAudioBridgeForInstance(instId: Int): String {
        stopAudioBridgeForInstance(instId)
        val sockPath = vault.audioSocketPath(instId)
        val token = TokenDeriver.deriveAudioToken(tokenManager.getOrCreateToken(), instId)
        val handle = NativeAudioBridge.nativeStartServer(sockPath, token)
        if (handle != 0L) {
            audioHandles[instId] = handle to token
        }
        return token
    }

    fun stopAudioBridgeForInstance(instId: Int) {
        audioHandles.remove(instId)?.let { (handle, _) ->
            NativeAudioBridge.nativeStopServer(handle)
        }
    }

    fun stopAllAudioBridges() {
        audioHandles.keys.toList().forEach { runCatching { stopAudioBridgeForInstance(it) } }
    }

    fun stopWatchingExternalDisplays() {
        runCatching { externalDisplayMgr.stopWatching() }
    }

    fun clearActiveSurfaceRef() {
        activeSurface = null
    }

    fun testContainerAudio(instId: Int) {
        scope.launch(Dispatchers.IO) {
            try {
                daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.audioSmokeTestScript()))
                Thread.sleep(250)
                val played = audioHandles[instId]?.first?.let { NativeAudioBridge.nativeBytesPlayed(it) } ?: 0L
                updateDesktop {
                    it.copy(
                        audioBytesPlayed = played,
                        desktopStatus = UiText.Res(R.string.desktop_status_audio_ok, played),
                    )
                }
            } catch (e: Exception) {
                updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_audio_error, e.message.orEmpty())) }
            }
        }
    }
}
