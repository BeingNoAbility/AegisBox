package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DisplaySessionCallback
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.NativeDisplayBridge
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPreset
import kotlinx.coroutines.CancellationException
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
 * Owns zero-copy AHardwareBuffer desktop presentation, deterministic 4-stage headless `Xlorie`
 * desktop pre-warm ([DesktopBootPhase]), 3D GPU smoke test, and pointer/keyboard input forwarding.
 * External DP displays and AAudio bridges are delegated to [DesktopAudioExternalBridge].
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

    private val displayOpLock = Any()
    private val bootedDesktopInstances = ConcurrentHashMap.newKeySet<Int>()
    private val attachGeneration = AtomicLong(0L)

    @Volatile private var displayHandle: Long = 0L
    @Volatile private var displayInstId: Int? = null
    @Volatile private var activeSurface: Surface? = null
    @Volatile private var lastSurfaceViewW: Int = 1280
    @Volatile private var lastSurfaceViewH: Int = 720
    @Volatile private var attachedViewW: Int = 0
    @Volatile private var attachedViewH: Int = 0
    @Volatile private var autoFullscreenAppliedForSession: Boolean = false
    @Volatile private var reconfigureJob: Job? = null
    @Volatile private var x11BootJob: Job? = null
    @Volatile private var desktopTestPattern: Boolean = false
    @Volatile private var presenterReconnectAttempts: Int = 0

    private val audioExternalBridge = DesktopAudioExternalBridge(
        app = app,
        scope = scope,
        daemon = daemon,
        vault = vault,
        tokenManager = tokenManager,
        desktopStateProvider = { _desktopState.value },
        liveStatusesProvider = liveStatusesProvider,
        updateDesktop = ::updateDesktop,
        onAttachExternalSurface = { instId, surface, w, h, displayId ->
            attachDesktopSurface(instId, surface, w, h, w, h, displayId = displayId)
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
    fun setDesktopFullscreen(enabled: Boolean) = updateDesktop { it.copy(desktopFullscreen = enabled) }
    fun toggleFpsOverlay() = updateDesktop { it.copy(showFpsOverlay = !it.showFpsOverlay) }
    fun toggleTouchpadMode() = updateDesktop { it.copy(touchpadMode = !it.touchpadMode) }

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
            attachDesktopSurface(instId, surf, target.width, target.height, lastSurfaceViewW, lastSurfaceViewH, desktopTestPattern)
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
        attachDesktopSurface(instId, surface, size.width, size.height, viewWidth, viewHeight, displayId = displayId)
    }

    fun openDesktopTab(instId: Int) {
        onOpenWorkspaceDesktop()
        val live = liveStatusesProvider()[instId]
        val cur = _desktopState.value
        val sameInstance = cur.desktopInstanceId == instId
        val alreadyBooting = sameInstance && cur.x11Booting
        val alreadyReady = (live?.xloriePid != null && bootedDesktopInstances.contains(instId)) ||
            (sameInstance && cur.desktopConnected && cur.desktopBootPhase == DesktopBootPhase.READY)
        if (!sameInstance) autoFullscreenAppliedForSession = false
        updateDesktop {
            it.copy(
                desktopInstanceId = instId,
                desktopBootPhase = when {
                    alreadyBooting -> it.desktopBootPhase
                    alreadyReady -> DesktopBootPhase.READY
                    else -> DesktopBootPhase.CONNECTING_DISPLAY
                },
                desktopBootError = if (alreadyBooting) it.desktopBootError else null,
                desktopStatus = if (alreadyReady || alreadyBooting) it.desktopStatus
                else UiText.Res(R.string.desktop_boot_connecting_display),
            )
        }
        if (alreadyReady) {
            maybeAutoEnterFullscreen()
        } else if (!alreadyBooting && daemon.isConnected) {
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
        if (!allowCpuFallback) presenterReconnectAttempts = 0
        scope.launch(Dispatchers.IO) {
            synchronized(displayOpLock) {
                if (activeSurface !== surface) return@synchronized
                attachDesktopSurfaceLocked(instId, surface, width, height, testPattern, allowCpuFallback, displayId)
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
        if (prevInst != null && prevInst != instId) autoFullscreenAppliedForSession = false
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
                            instId, surf, targetW, targetH, lastSurfaceViewW, lastSurfaceViewH,
                            testPattern = testPattern, allowCpuFallback = true, displayId = displayId,
                        )
                        return
                    }
                }
                updateDesktop {
                    it.copy(
                        desktopConnected = true,
                        gpuTrackLabel = label,
                        gpuName = gpuName,
                        desktopStatus = UiText.Res(R.string.desktop_status_connected, label, gpuName, targetW, targetH),
                    )
                }
                if (displayId == Display.DEFAULT_DISPLAY) maybeAutoEnterFullscreen()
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
                            Thread.sleep(350L * attempt)
                            if (displayInstId == instId && surf.isValid && daemon.isConnected) {
                                synchronized(displayOpLock) {
                                    attachDesktopSurfaceLocked(instId, surf, targetW, targetH, testPattern, allowCpuFallback, displayId)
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
        displayHandle.takeIf { it != 0L }?.let { NativeDisplayBridge.nativeUpdateSurfaceSize(it, viewWidth, viewHeight) }

        val st = _desktopState.value
        if (st.activeExternalDisplayId != null) return
        val preset = DesktopResolutionPreset.fromId(st.resolutionPreset)
        if (!DesktopResolutionPolicy.shouldReconfigureForViewportChange(attachedViewW, attachedViewH, viewWidth, viewHeight, preset)) {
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
            if (newSize.width == _desktopState.value.desktopWidth && newSize.height == _desktopState.value.desktopHeight) return@launch
            attachedViewW = lastSurfaceViewW
            attachedViewH = lastSurfaceViewH
            synchronized(displayOpLock) {
                attachDesktopSurfaceLocked(instId, surf, newSize.width, newSize.height, desktopTestPattern, false, Display.DEFAULT_DISPLAY)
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
            instId, surf, st.desktopWidth, st.desktopHeight, lastSurfaceViewW, lastSurfaceViewH,
            testPattern = desktopTestPattern, displayId = st.activeExternalDisplayId ?: Display.DEFAULT_DISPLAY,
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
        x11BootJob?.cancel(); x11BootJob = null
        activeSurface = null
        audioExternalBridge.clearExternalSurfaceRef()
        attachedViewW = 0; attachedViewH = 0
        autoFullscreenAppliedForSession = false
        synchronized(displayOpLock) {
            detachDesktopSurfaceLocked(resetFullscreen = true)
            updateDesktop {
                it.copy(
                    desktopInstanceId = null,
                    x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.IDLE,
                    desktopBootError = null,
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

    fun sendPointerAbsolute(x: Int, y: Int) {
        val st = _desktopState.value
        val cx = x.coerceIn(0, st.desktopWidth - 1)
        val cy = y.coerceIn(0, st.desktopHeight - 1)
        updateDesktop { it.copy(pointerX = cx, pointerY = cy) }
        displayHandle.takeIf { it != 0L }?.let { NativeDisplayBridge.nativeSendPointerMove(it, cx, cy) }
    }

    fun sendPointerRelative(dx: Float, dy: Float) {
        val st = _desktopState.value
        sendPointerAbsolute(
            (st.pointerX + (dx * 1.4f).toInt()).coerceIn(0, st.desktopWidth - 1),
            (st.pointerY + (dy * 1.4f).toInt()).coerceIn(0, st.desktopHeight - 1),
        )
    }

    fun sendPointerButton(button: Int, pressed: Boolean) {
        displayHandle.takeIf { it != 0L }?.let { NativeDisplayBridge.nativeSendPointerButton(it, button, pressed) }
    }

    fun sendPointerClick(button: Int) = scope.launch(Dispatchers.IO) {
        val h = displayHandle.takeIf { it != 0L } ?: return@launch
        NativeDisplayBridge.nativeSendPointerButton(h, button, true)
        Thread.sleep(25)
        NativeDisplayBridge.nativeSendPointerButton(h, button, false)
    }

    fun sendX11KeySym(keysym: Int, pressed: Boolean) {
        displayHandle.takeIf { it != 0L }?.let { NativeDisplayBridge.nativeSendKeyEvent(it, keysym, pressed, true) }
    }

    fun tapX11KeySym(keysym: Int) = scope.launch(Dispatchers.IO) {
        val h = displayHandle.takeIf { it != 0L } ?: return@launch
        NativeDisplayBridge.nativeSendKeyEvent(h, keysym, true, true)
        Thread.sleep(20)
        NativeDisplayBridge.nativeSendKeyEvent(h, keysym, false, true)
    }

    fun tapX11Chord(modifierKeySym: Int, keySym: Int) = scope.launch(Dispatchers.IO) {
        val h = displayHandle.takeIf { it != 0L } ?: return@launch
        NativeDisplayBridge.nativeSendKeyEvent(h, modifierKeySym, true, true); Thread.sleep(20)
        NativeDisplayBridge.nativeSendKeyEvent(h, keySym, true, true); Thread.sleep(25)
        NativeDisplayBridge.nativeSendKeyEvent(h, keySym, false, true); Thread.sleep(20)
        NativeDisplayBridge.nativeSendKeyEvent(h, modifierKeySym, false, true)
    }

    fun sendDesktopText(text: String) = scope.launch(Dispatchers.IO) {
        val h = displayHandle.takeIf { it != 0L } ?: return@launch
        for (cp in text.codePoints().toArray()) {
            val sym = NativeDisplayBridge.codePointToX11KeySym(cp) ?: continue
            NativeDisplayBridge.nativeSendKeyEvent(h, sym, true, true); Thread.sleep(10)
            NativeDisplayBridge.nativeSendKeyEvent(h, sym, false, true); Thread.sleep(10)
        }
    }

    private fun failDesktopBoot(err: UiText) = updateDesktop {
        it.copy(x11Booting = false, desktopBootPhase = DesktopBootPhase.FAILED, desktopBootError = err, desktopStatus = err)
    }

    fun launchRealX11Desktop(instId: Int) {
        x11BootJob?.cancel()
        x11BootJob = scope.launch(Dispatchers.IO) {
            updateDesktop {
                it.copy(
                    desktopInstanceId = instId,
                    x11Booting = true,
                    desktopBootPhase = DesktopBootPhase.CONNECTING_DISPLAY,
                    desktopBootError = null,
                    desktopStatus = UiText.Res(R.string.desktop_boot_connecting_display),
                )
            }
            try {
                // Stage 1: bounded handshake window for zero-copy presenter connection
                var waitedMs = 0L
                while (!_desktopState.value.desktopConnected && waitedMs < 2500L) {
                    delay(100L)
                    waitedMs += 100L
                }

                // Stage 2: fast environment check
                updateDesktop {
                    it.copy(
                        desktopBootPhase = DesktopBootPhase.CHECKING_ENV,
                        desktopStatus = UiText.Res(R.string.desktop_boot_checking_env),
                    )
                }
                val check = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.checkX11DesktopInstalledScript()))

                // Stage 3: first-time package setup (skipped on subsequent launches)
                if (check.exitCode != 0) {
                    updateDesktop {
                        it.copy(
                            desktopBootPhase = DesktopBootPhase.INSTALLING_DESKTOP,
                            desktopStatus = UiText.Res(R.string.desktop_boot_installing),
                        )
                    }
                    val ins = daemon.execCommand(instId, true, listOf("/bin/sh", "-c", GuestScripts.installX11DesktopScript()))
                    if (ins.exitCode != 0) {
                        failDesktopBoot(UiText.Res(R.string.desktop_status_x11_install_failed, ins.exitCode, (ins.stderr + ins.stdout).trim().take(140)))
                        return@launch
                    }
                }

                // Stage 4: start calm matte-graphite openbox + xterm workspace
                updateDesktop {
                    it.copy(
                        desktopBootPhase = DesktopBootPhase.STARTING_DESKTOP,
                        desktopStatus = UiText.Res(R.string.desktop_boot_starting),
                    )
                }
                val res = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.startX11DesktopScript()))
                if (res.exitCode == 0 && res.stdout.contains("X11_DESKTOP_LAUNCHED")) {
                    bootedDesktopInstances.add(instId)
                    updateDesktop {
                        it.copy(
                            x11Booting = false,
                            desktopBootPhase = DesktopBootPhase.READY,
                            desktopBootError = null,
                            desktopStatus = UiText.Res(R.string.desktop_status_live, it.desktopWidth, it.desktopHeight, it.displayRefreshHz, it.gpuTrackLabel),
                        )
                    }
                    maybeAutoEnterFullscreen()
                } else {
                    failDesktopBoot(UiText.Res(R.string.desktop_status_x11_output, (res.stdout + res.stderr).trim().take(140)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failDesktopBoot(UiText.Res(R.string.desktop_status_x11_error, e.message.orEmpty()))
            }
        }
    }

    fun launch3dGpuDemo(instId: Int) = scope.launch(Dispatchers.IO) {
        updateDesktop { it.copy(x11Booting = true, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_boot)) }
        try {
            val ins = daemon.execCommand(instId, true, listOf("/bin/sh", "-c", GuestScripts.install3dGpuDemoScript()))
            if (ins.exitCode != 0) {
                updateDesktop {
                    it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_install_failed, ins.exitCode, (ins.stderr + ins.stdout).take(120)))
                }
                return@launch
            }
            val res = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.run3dGpuDemoScript()))
            val glLine = res.stdout.lines().firstOrNull { it.startsWith("GLINFO=") }?.removePrefix("GLINFO=")?.trim()?.take(140)
                ?: (res.stdout + res.stderr).take(120)
            updateDesktop { it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_result, glLine)) }
        } catch (e: Exception) {
            updateDesktop { it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_error, e.message.orEmpty())) }
        }
    }

    fun toggleExternalMonitor(activityContext: Context, displayId: Int) = audioExternalBridge.toggleExternalMonitor(activityContext, displayId)
    fun ensureAudioBridgeForInstance(instId: Int): String = audioExternalBridge.ensureAudioBridgeForInstance(instId)
    fun startAudioBridgeForInstance(instId: Int): String = audioExternalBridge.startAudioBridgeForInstance(instId)
    fun stopAudioBridgeForInstance(instId: Int) { bootedDesktopInstances.remove(instId); audioExternalBridge.stopAudioBridgeForInstance(instId) }
    fun stopAllAudioBridges() { bootedDesktopInstances.clear(); audioExternalBridge.stopAllAudioBridges() }
    fun stopWatchingExternalDisplays() = audioExternalBridge.stopWatchingExternalDisplays()
    fun clearActiveSurfaceRef() { activeSurface = null }
    fun testContainerAudio(instId: Int) = audioExternalBridge.testContainerAudio(instId)
}
