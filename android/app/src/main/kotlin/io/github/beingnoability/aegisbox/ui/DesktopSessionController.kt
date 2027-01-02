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
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopResolutionPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import io.github.beingnoability.aegisbox.ui.workspace.ViewportTransform
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * Computes the deterministic pointer position to sync into X11 & [DesktopUiState] on surface
 * attach/reconnect/resize:
 * - Fresh session (`prevInstId != nextInstId`): centered at `(nextW / 2, nextH / 2)`.
 * - Same session with geometry change: proportional remap from `(prevW, prevH)` to `(nextW, nextH)`.
 * - Same session with unchanged geometry: preserve `(curX, curY)`.
 * All results are clamped to `0..(nextW - 1).coerceAtLeast(0)` / `0..(nextH - 1).coerceAtLeast(0)`.
 */
internal fun computeSyncedPointerPos(
    prevInstId: Int?,
    nextInstId: Int,
    prevW: Int,
    prevH: Int,
    nextW: Int,
    nextH: Int,
    curX: Int,
    curY: Int,
): Pair<Int, Int> {
    val maxX = (nextW - 1).coerceAtLeast(0)
    val maxY = (nextH - 1).coerceAtLeast(0)
    if (prevInstId != nextInstId) {
        return (nextW / 2).coerceIn(0, maxX) to (nextH / 2).coerceIn(0, maxY)
    }
    if (prevW > 0 && prevH > 0 && (prevW != nextW || prevH != nextH)) {
        val remappedX = ((curX.toLong() * nextW) / prevW).coerceIn(0L, maxX.toLong()).toInt()
        val remappedY = ((curY.toLong() * nextH) / prevH).coerceIn(0L, maxY.toLong()).toInt()
        return remappedX to remappedY
    }
    return curX.coerceIn(0, maxX) to curY.coerceIn(0, maxY)
}

/**
 * Owns zero-copy AHardwareBuffer desktop surface lifecycle, API 31+ HWC viewport transforms,
 * adaptive 20:9 / 4K RandR hot-resize, and swapchain presentation.
 * Delegates X11 boot/profile switching to [DesktopBootController], serialized FIFO input &
 * clipboard sync to [DesktopInputController], and external DP/AAudio to [DesktopAudioExternalBridge].
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val desktopInputDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val isSurfaceValidFn: (Surface) -> Boolean = { it.isValid },
    private val createDisplaySessionFn: (Surface, String, String, Int, Int, Int, Int, Boolean, DisplaySessionCallback) -> Long = {
            surface, sockPath, token, width, height, viewW, viewH, allowCpuFallback, cb ->
        NativeDisplayBridge.nativeCreateSession(surface, sockPath, token, width, height, viewW, viewH, allowCpuFallback, cb)
    },
    private val destroyDisplaySessionFn: (Long) -> Unit = { h -> NativeDisplayBridge.nativeDestroySession(h) },
    private val updateViewportFn: (Long, Int, Int, Int, Int, Float, Float, Int, Int) -> Unit = {
            h, cropL, cropT, cropR, cropB, scaleX, scaleY, posX, posY ->
        NativeDisplayBridge.nativeUpdateViewport(h, cropL, cropT, cropR, cropB, scaleX, scaleY, posX, posY)
    },
    private val updateSurfaceSizeFn: (Long, Int, Int) -> Unit = { h, vw, vh -> NativeDisplayBridge.nativeUpdateSurfaceSize(h, vw, vh) },
    private val sendPointerMoveFn: (Long, Int, Int) -> Unit = { h, x, y -> NativeDisplayBridge.nativeSendPointerMove(h, x, y) },
    private val setClipboardSyncFn: (Long, Boolean) -> Boolean = { h, en -> NativeDisplayBridge.setClipboardSyncEnabled(h, en) },
    private val sendTouchEventFn: (Long, Int, Int, Int, Int) -> Unit = { h, id, p, x, y -> NativeDisplayBridge.nativeSendTouchEvent(h, id, p, x, y) },
    private val onExternalInputReleased: (Int) -> Unit = {},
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
    @Volatile private var refDisplayLongPx: Int = 0
    @Volatile private var refDisplayShortPx: Int = 0
    @Volatile private var lastImeVisible: Boolean = false
    @Volatile private var pointerSyncedInstId: Int? = null
    @Volatile private var autoFullscreenEnabled: Boolean =
        runCatching { vault.getVaultSettings().desktopAutoFullscreen }.getOrDefault(false)
    @Volatile private var autoFullscreenAppliedForVisit: Boolean = false
    @Volatile private var pendingFullscreenSettle: Boolean = false
    @Volatile private var reconfigureJob: Job? = null
    @Volatile private var desktopTestPattern: Boolean = false
    @Volatile private var presenterReconnectAttempts: Int = 0

    private fun buildInitialDesktopState(): DesktopUiState {
        val prefs = runCatching { vault.getVaultSettings() }.getOrNull()
        val aspect = DesktopAspectMode.fromId(prefs?.desktopAspectMode)
        val scale = DesktopDisplayScale.fromId(prefs?.desktopDisplayScale)
        val input = DesktopInputMode.fromId(prefs?.desktopInputMode)
        val canvas = DesktopCanvasOrientation.fromId(prefs?.desktopCanvasOrientation)
        return DesktopUiState(
            displayRefreshHz = detectDeviceRefreshHz(),
            resolutionPreset = aspect.id,
            aspectMode = aspect.id,
            displayScale = scale.id,
            canvasOrientation = canvas.id,
            inputMode = input.id,
            touchpadMode = input == DesktopInputMode.TRACKPAD,
            cutoutSafeArea = prefs?.desktopCutoutSafeArea ?: false,
            keepScreenOn = prefs?.desktopKeepScreenOn ?: false,
            desktopDpi = scale.dpi,
            desktopCursorSize = scale.cursorSize,
        )
    }

    private val inputController = DesktopInputController(
        scope, { displayHandle }, { _desktopState.value }, ::updateDesktop, onStatusBanner, desktopInputDispatcher,
        sendPointerMoveFn = sendPointerMoveFn,
        onManualPasteRecorded = { clipboardSyncEngine.onManualPasteToLinux(it) },
        setClipboardSyncFn = setClipboardSyncFn,
        sendTouchEventFn = sendTouchEventFn,
        onViewportChanged = ::updateDesktopViewport,
    )

    private val installController = DesktopInstallController(
        daemon, vault, activeMaintenanceIds, hostStorageProvider, ::updateDesktop, onConfigsMutated, onRefreshTelemetry, pageSizeProvider,
    )

    private val bootController = DesktopBootController(
        scope, daemon, vault, installController, { _desktopState.value }, liveStatusesProvider,
        ::updateDesktop, onConfigsMutated, onRefreshTelemetry, onStatusBanner, onOpenWorkspaceDesktop,
        ::reconnectDesktopPresenter, ::maybeAutoEnterFullscreen, { autoFullscreenAppliedForVisit = false }, pageSizeProvider, ioDispatcher,
    )

    private val audioExternalBridge = DesktopAudioExternalBridge(
        app, scope, daemon, audioBridges, { _desktopState.value }, liveStatusesProvider, ::updateDesktop,
        onAttachExternalSurface = { instId, surface, w, h, displayId ->
            val t = DesktopResolutionPolicy.computeScaledResolution(
                w, h, DesktopAspectMode.AUTO_FIT, DesktopDisplayScale.NATIVE_100, true,
                DesktopCanvasOrientation.MATCH_WINDOW, 0, 0,
            )
            attachDesktopSurface(instId, surface, t.width, t.height, w, h, displayId = displayId, dpi = t.dpi, cursorSize = t.cursorSize)
        },
        onUpdateSurfaceSize = ::updateDesktopSurfaceSize,
        onDetachSurface = ::detachDesktopSurface,
    )

    private fun updateDesktop(transform: (DesktopUiState) -> DesktopUiState) = _desktopState.update(transform)

    /** Enters fullscreen once per visit ONLY when opt-in enabled, connected, non-external, and READY. */
    internal fun maybeAutoEnterFullscreen() {
        val st = _desktopState.value
        if (autoFullscreenEnabled && !autoFullscreenAppliedForVisit && st.desktopConnected &&
            st.activeExternalDisplayId == null && st.desktopBootPhase == DesktopBootPhase.READY
        ) {
            autoFullscreenAppliedForVisit = true
            if (!st.desktopFullscreen) pendingFullscreenSettle = true
            updateDesktop { it.withDesktopFullscreen(true) }
        }
    }

    fun detectDeviceRefreshHz(displayId: Int = Display.DEFAULT_DISPLAY): Int {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        return (disp?.mode?.refreshRate?.roundToInt() ?: 60).coerceIn(60, 144)
    }

    fun refreshDeviceHz(): Int = detectDeviceRefreshHz().also { hz -> updateDesktop { it.copy(displayRefreshHz = hz) } }
    fun setDesktopFullscreen(enabled: Boolean) {
        if (!enabled) autoFullscreenAppliedForVisit = true
        if (_desktopState.value.desktopFullscreen != enabled) pendingFullscreenSettle = true
        updateDesktop { if (enabled) it.withDesktopFullscreen(true) else it.withDesktopFullscreen(false).withSessionOrientationOverride(null) }
    }
    fun setSessionOrientationOverride(mode: DesktopOrientationMode?) =
        updateDesktop { it.withSessionOrientationOverride(mode) }

    fun updateReferenceDisplayBounds(longPx: Int, shortPx: Int) {
        val l = if (longPx > 0 && shortPx > 0) maxOf(longPx, shortPx) else 0
        val s = if (longPx > 0 && shortPx > 0) minOf(longPx, shortPx) else 0
        if (l == refDisplayLongPx && s == refDisplayShortPx) return
        refDisplayLongPx = l
        refDisplayShortPx = s
        updateDesktop { it.copy(refDisplayLongPx = l, refDisplayShortPx = s) }

        val st = _desktopState.value
        val surf = activeSurface ?: return
        if (st.desktopInstanceId == null || !isSurfaceValidFn(surf) || st.activeExternalDisplayId != null) return
        val mode = DesktopAspectMode.fromId(st.aspectMode)
        val canvas = DesktopCanvasOrientation.fromId(st.canvasOrientation)
        if (mode != DesktopAspectMode.AUTO_FIT || canvas == DesktopCanvasOrientation.MATCH_WINDOW) return
        val scale = DesktopDisplayScale.fromId(st.displayScale)
        val target = DesktopResolutionPolicy.computeScaledResolution(
            lastSurfaceViewW, lastSurfaceViewH, mode, scale, false, canvas, l, s,
        )
        if (target.width != st.desktopWidth || target.height != st.desktopHeight) {
            reconfigureRunningDesktopForCurrentPolicy(mode, scale, canvas)
        }
    }
    fun resetPointerSubpixelRemainder() = inputController.resetFractionalRemainder()
    fun toggleFpsOverlay() = updateDesktop { it.copy(showFpsOverlay = !it.showFpsOverlay) }

    fun toggleTouchpadMode() {
        val cur = DesktopInputMode.fromId(_desktopState.value.inputMode)
        val next = if (cur == DesktopInputMode.TRACKPAD) DesktopInputMode.DIRECT_TOUCH else DesktopInputMode.TRACKPAD
        inputController.resetFractionalRemainder()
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
        autoFullscreen: Boolean = autoFullscreenEnabled,
        canvasOrientation: String = _desktopState.value.canvasOrientation,
        keepScreenOn: Boolean = _desktopState.value.keepScreenOn,
        reconfigureIfChanged: Boolean = true,
    ) {
        val mode = DesktopAspectMode.fromId(aspectMode)
        val scale = DesktopDisplayScale.fromId(displayScale)
        val inMode = DesktopInputMode.fromId(inputMode)
        val canvas = DesktopCanvasOrientation.fromId(canvasOrientation)
        val prev = _desktopState.value
        val geomChanged = prev.aspectMode != mode.id || prev.displayScale != scale.id || prev.canvasOrientation != canvas.id
        val inputModeChanged = prev.inputMode != inMode.id
        autoFullscreenEnabled = autoFullscreen
        if (inputModeChanged) {
            inputController.resetFractionalRemainder()
        }

        updateDesktop {
            it.copy(
                aspectMode = mode.id,
                displayScale = scale.id,
                canvasOrientation = canvas.id,
                resolutionPreset = mode.id,
                inputMode = inMode.id,
                touchpadMode = inMode == DesktopInputMode.TRACKPAD,
                cutoutSafeArea = cutoutSafeArea,
                keepScreenOn = keepScreenOn,
            )
        }

        if (reconfigureIfChanged && geomChanged) {
            reconfigureRunningDesktopForCurrentPolicy(mode, scale, canvas)
        }
    }

    fun setDesktopResolutionPreset(presetId: String) {
        val mode = DesktopAspectMode.fromLegacyPresetId(presetId)
        val st = _desktopState.value
        val scale = DesktopDisplayScale.fromId(st.displayScale)
        val canvas = DesktopCanvasOrientation.fromId(st.canvasOrientation)
        updateDesktop { it.copy(aspectMode = mode.id, resolutionPreset = mode.id) }
        reconfigureRunningDesktopForCurrentPolicy(mode, scale, canvas)
    }

    private fun reconfigureRunningDesktopForCurrentPolicy(
        mode: DesktopAspectMode,
        scale: DesktopDisplayScale,
        canvas: DesktopCanvasOrientation = DesktopCanvasOrientation.fromId(_desktopState.value.canvasOrientation),
    ) {
        val st = _desktopState.value
        val instId = st.desktopInstanceId ?: return
        val surf = activeSurface ?: return
        if (!isSurfaceValidFn(surf) || st.activeExternalDisplayId != null) return
        val target = DesktopResolutionPolicy.computeScaledResolution(
            lastSurfaceViewW, lastSurfaceViewH, mode, scale, false, canvas, refDisplayLongPx, refDisplayShortPx,
        )
        if (target.width != st.desktopWidth || target.height != st.desktopHeight || target.dpi != st.desktopDpi) {
            reconfigureJob?.cancel()
            updateDesktop { it.copy(viewportState = DesktopViewportState()) }
            attachedViewW = lastSurfaceViewW
            attachedViewH = lastSurfaceViewH
            attachDesktopSurface(
                instId, surf, target.width, target.height, lastSurfaceViewW, lastSurfaceViewH,
                testPattern = desktopTestPattern, dpi = target.dpi, cursorSize = target.cursorSize,
            )
            if (target.dpi != st.desktopDpi || target.dpi != 96 || target.cursorSize != 24) {
                applyRuntimeDpiCursorAsync(instId, target.dpi, target.cursorSize)
            }
        }
    }

    private fun applyRuntimeDpiCursorAsync(instId: Int, dpi: Int, cursorSize: Int) {
        if (!daemon.isConnected) return
        scope.launch(ioDispatcher) {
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
        updateViewportFn(handle, r.cropL, r.cropT, r.cropR, r.cropB, r.scaleX, r.scaleY, r.posX, r.posY)
    }

    fun attachDesktopSurfaceAdaptive(instId: Int, surface: Surface, viewWidth: Int, viewHeight: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        val st = _desktopState.value
        val isExternal = displayId != Display.DEFAULT_DISPLAY
        val mode = if (isExternal) DesktopAspectMode.AUTO_FIT else DesktopAspectMode.fromId(st.aspectMode)
        val scale = if (isExternal) DesktopDisplayScale.NATIVE_100 else DesktopDisplayScale.fromId(st.displayScale)
        val canvas = if (isExternal) DesktopCanvasOrientation.MATCH_WINDOW else DesktopCanvasOrientation.fromId(st.canvasOrientation)
        val refLong = if (isExternal) 0 else refDisplayLongPx
        val refShort = if (isExternal) 0 else refDisplayShortPx
        val target = DesktopResolutionPolicy.computeScaledResolution(
            viewWidth, viewHeight, mode, scale, isExternal, canvas, refLong, refShort,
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
        scope.launch(ioDispatcher) {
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
        if (!isSurfaceValidFn(surface) || activeSurface !== surface) return
        val prevState = _desktopState.value
        val prevInst = prevState.desktopInstanceId
        val prevW = prevState.desktopWidth
        val prevH = prevState.desktopHeight
        val curX = prevState.pointerX
        val curY = prevState.pointerY
        val switchingInstance = (prevInst != null && prevInst != instId) ||
            (pointerSyncedInstId != null && pointerSyncedInstId != instId)
        if (switchingInstance) {
            autoFullscreenAppliedForVisit = false
        }
        detachDesktopSurfaceLocked(resetFullscreen = false, clearSessionOverride = switchingInstance)
        if (prevInst != null && prevInst != instId) {
            clipboardSyncEngine.resetSession(keepEnabled = false)
        }
        val savedClipSync = runCatching {
            vault.listConfigs().firstOrNull { it.id == instId }?.clipboardSync == true
        }.getOrDefault(false)
        clipboardSyncEngine.setSyncEnabled(savedClipSync)
        val (targetW, targetH) = clampDisplayGeometry(width, height)
        val (initX, initY) = computeSyncedPointerPos(
            pointerSyncedInstId, instId, prevW, prevH, targetW, targetH, curX, curY,
        )
        inputController.resetFractionalRemainder()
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
                pointerX = initX,
                pointerY = initY,
                desktopDpi = safeDpi,
                desktopCursorSize = safeCursor,
                surfaceViewWidth = lastSurfaceViewW,
                surfaceViewHeight = lastSurfaceViewH,
                sessionOrientationOverride = if (switchingInstance) null else it.sessionOrientationOverride,
                desktopStatus = UiText.Res(R.string.desktop_status_allocating, targetW, targetH),
            )
        }

        val cb = object : DisplaySessionCallback {
            override fun onGpuStatus(trackId: Int, hasDmabuf: Boolean, gpuName: String) {
                presenterReconnectAttempts = 0
                val label = UiMessageMapper.gpuTrackLabel(trackId)
                if (trackId == 3 && !allowCpuFallback) {
                    val surf = activeSurface
                    if (surf != null && isSurfaceValidFn(surf)) {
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
                pointerSyncedInstId = instId
                inputController.syncPointerAbsolute(initX, initY)
                inputController.enqueueClipboardSyncState { clipboardSyncEngine.isActive() }
                if (displayId == Display.DEFAULT_DISPLAY) maybeAutoEnterFullscreen()
            }

            override fun onRemoteClipboardChanged(utf8Bytes: ByteArray) {
                val act = clipboardSyncEngine.onRemoteLinuxClipboard(utf8Bytes)
                if (act is LinuxToAndroidAction.WriteToAndroid) _remoteClipboardEvents.tryEmit(act.text)
            }

            override fun onRemoteCursorPos(x: Int, y: Int) = inputController.syncRemoteCursorPosition(x, y)
            override fun onExternalInputReleased(reason: Int) = this@DesktopSessionController.onExternalInputReleased(reason)

            override fun onFrameStats(fps: Int, totalFrames: Int) {
                updateDesktop { it.copy(desktopConnected = fps > 0 || totalFrames > 0, desktopFps = fps, desktopTotalFrames = totalFrames) }
            }

            override fun onError(message: String) {
                val status = if (message == "PRESENTER_DISCONNECTED") UiText.Res(R.string.desktop_status_reconnecting)
                else UiText.Res(R.string.desktop_status_error, message)
                updateDesktop { it.copy(desktopConnected = false, desktopFps = 0, desktopStatus = status) }
                if (message == "PRESENTER_DISCONNECTED" && displayInstId == instId && presenterReconnectAttempts < 3) {
                    val attempt = ++presenterReconnectAttempts
                    val surf = activeSurface
                    if (surf != null && isSurfaceValidFn(surf)) {
                        scope.launch(ioDispatcher) {
                            delay(350L * attempt)
                            if (attachGeneration.get() == genAtAttach &&
                                displayInstId == instId && isSurfaceValidFn(surf) && daemon.isConnected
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

        val handle = createDisplaySessionFn(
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
            updateSurfaceSizeFn(h, viewWidth, viewHeight)
            applyViewportToNative(h, cur.desktopWidth, cur.desktopHeight, viewWidth, viewHeight, clampedVp)
        }

        if (cur.activeExternalDisplayId != null) return
        val mode = DesktopAspectMode.fromId(cur.aspectMode)
        val scale = DesktopDisplayScale.fromId(cur.displayScale)
        val canvas = DesktopCanvasOrientation.fromId(cur.canvasOrientation)
        if (!DesktopResolutionPolicy.shouldReconfigureForViewportChange(
                attachedViewW, attachedViewH, viewWidth, viewHeight, mode, scale, false, imeVisible,
                canvas, refDisplayLongPx, refDisplayShortPx,
            )
        ) {
            reconfigureJob?.cancel(); reconfigureJob = null; pendingFullscreenSettle = false; return
        }
        val instId = cur.desktopInstanceId ?: return
        val debounceMs = DesktopResolutionPolicy.reconfigureDebounceMs(attachedViewW, attachedViewH, viewWidth, viewHeight, pendingFullscreenSettle)
        reconfigureJob?.cancel()
        reconfigureJob = scope.launch(ioDispatcher) {
            delay(debounceMs); pendingFullscreenSettle = false
            if (lastImeVisible) return@launch
            val surf = activeSurface ?: return@launch
            val stNow = _desktopState.value
            if (!isSurfaceValidFn(surf) || stNow.activeExternalDisplayId != null) return@launch
            val newTarget = DesktopResolutionPolicy.computeScaledResolution(
                lastSurfaceViewW, lastSurfaceViewH,
                DesktopAspectMode.fromId(stNow.aspectMode), DesktopDisplayScale.fromId(stNow.displayScale),
                false, DesktopCanvasOrientation.fromId(stNow.canvasOrientation), refDisplayLongPx, refDisplayShortPx,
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
        if (!isSurfaceValidFn(surf)) return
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
        val leavingDesktop = expectedSurface == null
        if (leavingDesktop) {
            reconfigureJob?.cancel(); reconfigureJob = null; pendingFullscreenSettle = false
            activeSurface = null; attachedViewW = 0; attachedViewH = 0
        }
        scope.launch(ioDispatcher) {
            synchronized(displayOpLock) {
                if (expectedSurface != null) {
                    if (activeSurface !== expectedSurface) return@synchronized
                    reconfigureJob?.cancel(); reconfigureJob = null
                    activeSurface = null; attachedViewW = 0; attachedViewH = 0
                } else if (attachGeneration.get() != genAtDetach) {
                    return@synchronized
                }
                if (leavingDesktop) {
                    autoFullscreenAppliedForVisit = false
                }
                detachDesktopSurfaceLocked(
                    resetFullscreen = leavingDesktop,
                    clearSessionOverride = leavingDesktop,
                )
            }
        }
    }

    fun detachDesktopSurfaceSync() {
        attachGeneration.incrementAndGet()
        reconfigureJob?.cancel(); reconfigureJob = null; pendingFullscreenSettle = false
        bootController.cancelBootJob()
        activeSurface = null
        audioExternalBridge.clearExternalSurfaceRef()
        attachedViewW = 0; attachedViewH = 0
        pointerSyncedInstId = null
        autoFullscreenAppliedForVisit = false
        inputController.resetFractionalRemainder()
        clipboardSyncEngine.resetSession(keepEnabled = false)
        synchronized(displayOpLock) {
            detachDesktopSurfaceLocked(resetFullscreen = true, clearSessionOverride = true)
            updateDesktop {
                it.copy(
                    desktopInstanceId = null, sessionOrientationOverride = null, x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.IDLE, desktopBootError = null, viewportState = DesktopViewportState(),
                )
            }
        }
    }

    private fun detachDesktopSurfaceLocked(
        resetFullscreen: Boolean = true,
        clearSessionOverride: Boolean = false,
    ) {
        val h = displayHandle
        val id = displayInstId
        displayHandle = 0L
        displayInstId = null
        if (h != 0L) runCatching { sendTouchEventFn(h, 0, NativeDisplayBridge.TOUCH_PHASE_CANCEL_ALL, 0, 0) }
        if (id != null) runCatching { daemon.stopPresenter(id) }
        if (h != 0L) destroyDisplaySessionFn(h)
        updateDesktop {
            it.copy(
                desktopConnected = false,
                desktopFps = 0,
                desktopFullscreen = if (resetFullscreen) false else it.desktopFullscreen,
                sessionOrientationOverride = if (clearSessionOverride) null else it.sessionOrientationOverride,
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
    fun sendSmoothScroll(dx1000: Int, dy1000: Int) = inputController.sendSmoothScroll(dx1000, dy1000)
    fun sendTouchEvent(touchId: Int, phase: Int, xFp16: Int, yFp16: Int) = inputController.sendTouchEvent(touchId, phase, xFp16, yFp16)
    fun sendTouchCancelAll() = inputController.sendTouchCancelAll()
    fun sendStylusEvent(flags: Int, pressure: Int, tiltX: Int, tiltY: Int, rotation: Int, xFp16: Int, yFp16: Int) = inputController.sendStylusEvent(flags, pressure, tiltX, tiltY, rotation, xFp16, yFp16)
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
        val act = clipboardSyncEngine.onAndroidClipboardEvent(meta, readText)
        if (act is AndroidToLinuxAction.PushToLinux) {
            scope.launch(Dispatchers.IO) { inputController.syncDesktopClipboard(act.text) }
        }
    }

    fun onAndroidClipboardWritten(timestampMs: Long) = clipboardSyncEngine.recordAndroidClipWritten(timestampMs)

    // Boot, profile switch & GPU smoke delegates
    fun openDesktopTab(instId: Int) = bootController.openDesktopTab(instId)
    fun launchRealX11Desktop(instId: Int, overrideProfileId: String? = null) = bootController.launchRealX11Desktop(instId, overrideProfileId)
    fun probeDesktopEnvironments(instId: Int) = bootController.probeDesktopEnvironments(instId)
    fun setDefaultDesktopProfileOnly(cfg: InstanceConfig, profileId: String) = bootController.setDefaultDesktopProfileOnly(cfg, profileId)
    fun installOrSwitchDesktopProfile(
        cfg: InstanceConfig, profileId: String, openDesktopAfter: Boolean,
        startInstanceSync: suspend (InstanceConfig) -> Boolean, onDesktopOpened: () -> Unit = {},
    ) = bootController.installOrSwitchDesktopProfile(cfg, profileId, openDesktopAfter, startInstanceSync, onDesktopOpened)
    fun cancelDesktopInstall(instId: Int) = bootController.cancelDesktopInstall(instId)
    fun fallbackDesktopToOpenbox(instId: Int) = bootController.fallbackDesktopToOpenbox(instId)
    fun openRawX11Display(instId: Int) = bootController.openRawX11Display(instId)
    fun launch3dGpuDemo(instId: Int) = bootController.launch3dGpuDemo(instId)

    // External monitor & AAudio bridge delegates
    fun setExternalDisplayHideSystemCursor(hide: Boolean) = audioExternalBridge.setExternalDisplayHideSystemCursor(hide)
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
    fun resetAfterWipe() {
        clearUiSessionState()
        val prev = _desktopState.value
        _desktopState.value = buildInitialDesktopState().copy(
            surfaceViewWidth = prev.surfaceViewWidth, surfaceViewHeight = prev.surfaceViewHeight,
            refDisplayLongPx = prev.refDisplayLongPx, refDisplayShortPx = prev.refDisplayShortPx,
        )
    }
    fun stopAllAudioBridges() {
        clearUiSessionState()
        audioExternalBridge.stopAllAudioBridges()
    }
    fun stopWatchingExternalDisplays() = audioExternalBridge.stopWatchingExternalDisplays()
    fun clearActiveSurfaceRef() { activeSurface = null }
    fun testContainerAudio(instId: Int) = audioExternalBridge.testContainerAudio(instId)
}
