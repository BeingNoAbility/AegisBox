package io.github.beingnoability.aegisbox.ui.workspace

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.Surface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.DesktopBootPhase
import io.github.beingnoability.aegisbox.ui.components.EmptyStateCard
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
internal fun DesktopWorkspaceView(
    vm: AegisViewModel,
    state: AegisUiState,
    modifier: Modifier = Modifier,
    onOpenExtraKeyEditor: (String) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val density = LocalDensity.current
    val instId = desktop.desktopInstanceId?.takeIf { state.liveStatuses[it]?.state == "Running" }
        ?: state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    val activeCfg = state.configs.firstOrNull { it.id == (instId ?: desktop.desktopInstanceId) }
    val clipboardSyncEnabled = activeCfg?.clipboardSync == true
    val canToggleClipboardSync = activeCfg != null && !state.busy
    val canExchangeFiles = activeCfg != null && state.daemonConnected && !state.busy &&
        state.liveStatuses[activeCfg.id]?.state.equals("Running", ignoreCase = true)
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    var showIme by remember { mutableStateOf(false) }
    var showExtraKeysBar by remember { mutableStateOf(false) }
    var desktopModifiers by remember { mutableStateOf(ExtraKeyModifiers()) }
    var showGestureGuide by remember { mutableStateOf(false) }
    var modeHintMode by remember { mutableStateOf<DesktopInputMode?>(null) }
    var longPressOriginPx by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var extraKeysHeightPx by remember { mutableIntStateOf(0) }
    var surfaceViewRef by remember { mutableStateOf<AegisDesktopSurfaceView?>(null) }

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > 0
    var prevImeVisible by remember { mutableStateOf(false) }

    fun readAndroidClipboardText(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    LaunchedEffect(imeVisible) {
        if (prevImeVisible && !imeVisible) showIme = false
        prevImeVisible = imeVisible
    }

    LaunchedEffect(modeHintMode) {
        if (modeHintMode != null) {
            delay(1500L)
            modeHintMode = null
        }
    }

    // Smoothly push viewport up via HWC whenever soft keyboard / extra keys would obscure cursor
    LaunchedEffect(
        imeBottomPx,
        extraKeysHeightPx,
        showIme,
        showExtraKeysBar,
        desktop.pointerY,
        desktop.desktopWidth,
        desktop.desktopHeight,
        desktop.surfaceViewWidth,
        desktop.surfaceViewHeight,
        desktop.viewportState.zoom,
        desktop.viewportState.panY,
    ) {
        val vw = desktop.surfaceViewWidth
        val vh = desktop.surfaceViewHeight
        if (vw <= 0 || vh <= 0) return@LaunchedEffect
        val barPx = if (showIme || imeVisible || showExtraKeysBar) extraKeysHeightPx else 0
        val obscuredPx = (imeBottomPx + barPx).toFloat()
        val pushY = if (obscuredPx > 0f && (imeVisible || showIme || showExtraKeysBar)) {
            ViewportTransform.computeImePushUpOffset(
                cursorDesktopY = desktop.pointerY,
                desktopW = desktop.desktopWidth,
                desktopH = desktop.desktopHeight,
                viewW = vw,
                viewH = vh,
                state = desktop.viewportState,
                obscuredBottomPx = obscuredPx,
            )
        } else {
            0f
        }
        if (abs(pushY - desktop.viewportState.imeOffsetY) > 1f) {
            vm.updateDesktopViewport(desktop.viewportState.copy(imeOffsetY = pushY))
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            surfaceViewRef?.hideSoftKeyboard()
            vm.requestOrientationRestore()
            if (vm.desktopState.value.activeExternalDisplayId == null) {
                vm.detachDesktopSurface()
            }
        }
    }

    if (showGestureGuide) {
        DesktopGestureGuideDialog(onDismiss = { showGestureGuide = false })
    }

    DesktopClipboardSyncEffect(
        desktopVisible = instId != null && desktop.desktopConnected,
        syncEnabled = clipboardSyncEnabled,
        remoteClipEvents = vm.remoteClipboardEvents,
        onActiveFocusChanged = { vm.onDesktopClipboardFocusChanged(it) },
        onAndroidClipInspect = { ts, sensitive, isText, isAegis, readText ->
            vm.onAndroidClipboardInspect(ts, sensitive, isText, isAegis, readText)
        },
        onAndroidClipWritten = { vm.onAndroidClipboardWritten(it) },
        resyncEpoch = desktop.clipboardResyncEpoch,
    )

    val shape = if (desktop.desktopFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(12.dp)
    val showPreWarm = instId != null && desktop.desktopBootPhase != DesktopBootPhase.IDLE &&
        desktop.desktopBootPhase != DesktopBootPhase.READY
    val gestureConfig = remember(
        state.desktopInputMode,
        state.desktopTouchSensitivity,
        state.desktopNaturalScroll,
        state.desktopZeroLatencyTap,
        state.desktopThreeFingerTap,
    ) { state.toDesktopGestureConfig() }
    val desktopExtraKeys = remember(
        state.desktopExtraKeysJson,
        state.terminalExtraKeysJson,
        state.shareExtraKeysLayout,
    ) { state.resolvedDesktopExtraKeys() }

    DesktopExchangeBridgeHost(
        exchangeFilesByInstance = state.exchangeFilesByInstance,
        exchangeFilesLoadingInstanceId = state.exchangeFilesLoadingInstanceId,
        exchangeFilesErrorByInstance = state.exchangeFilesErrorByInstance,
        onListExchangeFiles = { vm.listExchangeFiles(it) },
        onSendFile = { targetId, uri -> vm.sendSafFileToExchange(targetId, uri) },
        onExportFile = { targetId, name, uri -> vm.exportExchangeFileToUri(targetId, name, uri) },
    ) { exchangeActions ->
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .heightIn(min = 180.dp)
            .background(semantic.terminalCanvas, shape)
            .let { if (desktop.desktopFullscreen) it else it.border(0.75.dp, semantic.terminalBorder, shape) },
    ) {
        val containerW = with(density) { maxWidth.toPx() }
        val containerH = with(density) { maxHeight.toPx() }

        when {
            instId == null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyStateCard(
                        modifier = Modifier.padding(16.dp),
                        icon = Icons.Rounded.DesktopWindows,
                        title = stringResource(R.string.workspace_desktop),
                        body = stringResource(R.string.workspace_desktop_empty),
                    )
                }
            }
            desktop.activeExternalDisplayId != null -> {
                ExternalMonitorTrackpadSurface(
                    pointerX = desktop.pointerX,
                    pointerY = desktop.pointerY,
                    onRelativeMove = { dx, dy -> vm.sendPointerRelative(dx, dy) },
                    onClick = { btn -> vm.sendPointerClick(btn) },
                )
            }
            else -> {
                // Always fill 100% of host container (or cutout-safe region if user opted in).
                // Fixed 16:9 presets are letterboxed in SurfaceFlinger HWC via nativeUpdateViewport.
                val surfaceMod = Modifier
                    .fillMaxSize()
                    .let { if (desktop.cutoutSafeArea) it.windowInsetsPadding(WindowInsets.displayCutout) else it }
                    .testTag("desktop_surface_view")
                key(instId) {
                    AndroidView(
                        modifier = surfaceMod,
                        factory = { ctx ->
                            AegisDesktopSurfaceView(ctx).apply {
                                surfaceViewRef = this
                                callbacks = object : AegisDesktopSurfaceView.Callbacks {
                                    override fun onSurfaceReady(surface: Surface, width: Int, height: Int) {
                                        vm.attachDesktopSurfaceAdaptive(instId, surface, width, height)
                                    }
                                    override fun onSurfaceResized(width: Int, height: Int, imeVisible: Boolean) {
                                        vm.updateDesktopSurfaceSize(width, height, imeVisible)
                                    }
                                    override fun onSurfaceDestroyed(surface: Surface) {
                                        vm.detachDesktopSurface(expectedSurface = surface)
                                    }
                                    override fun onPointerAbsolute(x: Int, y: Int) = vm.sendPointerAbsolute(x, y)
                                    override fun onPointerMoveExact(dx: Float, dy: Float) = vm.sendPointerMoveExact(dx, dy)
                                    override fun onPointerButton(button: Int, pressed: Boolean) = vm.sendPointerButton(button, pressed)
                                    override fun onAtomicPointerClick(modifierKeySyms: List<Int>, button: Int) =
                                        vm.sendAtomicPointerClick(modifierKeySyms, button)
                                    override fun onAtomicScroll(modifierKeySyms: List<Int>, button: Int) =
                                        vm.sendAtomicScroll(modifierKeySyms, button)
                                    override fun onAtomicChord(modifierKeySyms: List<Int>, mainKeySym: Int) =
                                        vm.sendAtomicChord(modifierKeySyms, mainKeySym)
                                    override fun onRawKeySym(keySym: Int, pressed: Boolean) = vm.sendX11KeySym(keySym, pressed)
                                    override fun onSendText(text: String) = vm.sendDesktopText(text)
                                    override fun onViewportChange(next: DesktopViewportState) = vm.updateDesktopViewport(next)
                                    override fun onLongPressFeedback(screenX: Float, screenY: Float) {
                                        longPressOriginPx = screenX to screenY
                                    }
                                    override fun getModifiers(): ExtraKeyModifiers = desktopModifiers
                                    override fun onConsumeLatchedModifiers() {
                                        desktopModifiers = desktopModifiers.consumeLatched()
                                    }
                                    override fun getPointerPos(): Pair<Int, Int> =
                                        vm.desktopState.value.let { it.pointerX to it.pointerY }
                                }
                            }
                        },
                        update = { view ->
                            surfaceViewRef = view
                            view.syncState(
                                desktopWidth = desktop.desktopWidth,
                                desktopHeight = desktop.desktopHeight,
                                viewport = desktop.viewportState,
                                gestureConfig = gestureConfig,
                                isImeVisible = imeVisible,
                            )
                        },
                    )
                }
            }
        }

        if (instId != null) {
            DesktopPreWarmOverlay(
                visible = showPreWarm,
                desktop = desktop,
                onRetry = { vm.launchRealX11Desktop(instId) },
                onCancelInstall = { vm.cancelDesktopInstall(instId) },
                onFallbackOpenbox = { vm.fallbackDesktopToOpenbox(instId) },
                onOpenRawX11 = { vm.openRawX11Display(instId) },
            )
        }

        if (desktop.x11Booting && !showPreWarm) {
            LinearProgressIndicator(
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(3.dp),
                color = cs.primary,
                trackColor = semantic.terminalInk.copy(alpha = 0.14f),
            )
        }

        // Matte monochrome USB-C DP badge (cutout-safe)
        desktop.externalMonitors.firstOrNull()?.let { mon ->
            val active = desktop.activeExternalDisplayId == mon.displayId
            OutlinedButton(
                onClick = { vm.toggleExternalMonitor(context, mon.displayId) },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                    .padding(10.dp)
                    .testTag("desktop_dp_badge"),
                shape = RoundedCornerShape(AegisRadius.pill),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                border = BorderStroke(0.75.dp, if (active) cs.primary else semantic.terminalBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (active) cs.primary else semantic.terminalCanvas.copy(alpha = 0.86f),
                    contentColor = if (active) cs.onPrimary else semantic.terminalInk,
                ),
            ) {
                if (active) {
                    StatusDot(color = cs.onPrimary, size = 5.dp)
                } else {
                    Icon(Icons.Rounded.DesktopWindows, contentDescription = null, modifier = Modifier.size(14.dp))
                }
                Text(
                    text = if (active) " " + stringResource(R.string.workspace_dp_active) else " DP ${mon.width}×${mon.height}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (instId != null && !showPreWarm && (!desktop.desktopConnected || desktop.desktopBootPhase == DesktopBootPhase.IDLE) && !desktop.x11Booting) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Start))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val btnColors = ButtonDefaults.outlinedButtonColors(
                    containerColor = semantic.terminalCanvas.copy(alpha = 0.86f),
                    contentColor = semantic.terminalInk,
                )
                val btnBorder = BorderStroke(0.75.dp, semantic.terminalBorder)
                OutlinedButton(
                    onClick = { vm.reconnectDesktopPresenter() },
                    shape = RoundedCornerShape(AegisRadius.control),
                    border = btnBorder,
                    colors = btnColors,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.action_reconnect), fontSize = 12.sp) }
                OutlinedButton(
                    onClick = { vm.launchRealX11Desktop(instId) },
                    shape = RoundedCornerShape(AegisRadius.control),
                    border = btnBorder,
                    colors = btnColors,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.workspace_start_desktop), fontSize = 12.sp) }
            }
        }

        if (instId != null && !showPreWarm) {
            DesktopLongPressRing(originPx = longPressOriginPx, onFinished = { longPressOriginPx = null })
            DesktopZoomResetPill(
                zoom = desktop.viewportState.zoom,
                onReset = { vm.updateDesktopViewport(desktop.viewportState.copy(zoom = 1f, panX = 0f, panY = 0f)) },
            )
            DesktopFpsOverlayPill(desktop = desktop)

            DesktopFloatingControlBall(
                desktop = desktop,
                containerWidthPx = containerW,
                containerHeightPx = containerH,
                showImeBar = showIme || imeVisible,
                showExtraKeysBar = showExtraKeysBar,
                landscapeLocked = isLandscape,
                onToggleFullscreen = { vm.setDesktopFullscreen(!desktop.desktopFullscreen) },
                onToggleRotate = {
                    val targetLandscape = !isLandscape
                    vm.setManualLandscapeLocked(targetLandscape)
                    context.findHostActivity()?.requestedOrientation = if (targetLandscape) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }
                },
                onToggleTouchpad = { modeHintMode = vm.toggleDesktopInputMode() },
                onSelectPreset = { vm.setDesktopAspectMode(it) },
                onSelectAspectMode = { vm.setDesktopAspectMode(it) },
                onSelectDisplayScale = { vm.setDesktopDisplayScale(it) },
                onToggleFps = { vm.toggleFpsOverlay() },
                onToggleIme = {
                    val next = !(showIme || imeVisible)
                    showIme = next
                    if (next) {
                        showExtraKeysBar = true
                        surfaceViewRef?.showSoftKeyboard()
                    } else {
                        surfaceViewRef?.hideSoftKeyboard()
                    }
                },
                onToggleExtraKeys = {
                    showExtraKeysBar = !showExtraKeysBar
                    if (!showExtraKeysBar && (showIme || imeVisible)) {
                        showIme = false
                        surfaceViewRef?.hideSoftKeyboard()
                    }
                },
                onToggleCutoutSafeArea = { vm.setDesktopCutoutSafeArea(!desktop.cutoutSafeArea) },
                onOpenGestureGuide = { showGestureGuide = true },
                onOpenCustomizeKeys = {
                    if (desktop.desktopFullscreen) vm.setDesktopFullscreen(false)
                    onOpenExtraKeyEditor("desktop")
                },
                onPasteClipboard = { vm.pasteClipboardToDesktop(readAndroidClipboardText()) },
                onToggleExternalMonitor = { displayId -> vm.toggleExternalMonitor(context, displayId) },
                onReconnect = { vm.reconnectDesktopPresenter() },
                clipboardSyncEnabled = clipboardSyncEnabled,
                canToggleClipboardSync = canToggleClipboardSync,
                canExchangeFiles = canExchangeFiles,
                onToggleClipboardSync = {
                    activeCfg?.let { vm.updateInstanceClipboardSync(it.id, !it.clipboardSync) }
                },
                onSendExchangeFile = {
                    activeCfg?.let { exchangeActions.onSendFile(it.id) }
                },
                onExportExchangeFile = {
                    activeCfg?.let { exchangeActions.onExportFile(it.id) }
                },
            )

            DesktopModeHintPill(
                visible = modeHintMode != null,
                mode = modeHintMode ?: DesktopInputMode.fromId(desktop.inputMode),
            )
        }

        // Shared multi-row AegisExtraKeysBar floating above soft keyboard (never resizes swapchain)
        if (instId != null && !showPreWarm && (showIme || imeVisible || showExtraKeysBar)) {
            AegisExtraKeysBar(
                layout = desktopExtraKeys,
                modifiers = desktopModifiers,
                onModifiersChange = { desktopModifiers = it },
                onKeyTriggered = { keyId ->
                    when (keyId) {
                        ExtraKeyId.PASTE -> vm.pasteClipboardToDesktop(readAndroidClipboardText())
                        ExtraKeyId.KEYBOARD -> {
                            val next = !(showIme || imeVisible)
                            showIme = next
                            if (next) surfaceViewRef?.showSoftKeyboard() else surfaceViewRef?.hideSoftKeyboard()
                        }
                        else -> {
                            resolveDesktopX11Chord(keyId, desktopModifiers)?.let { chord ->
                                vm.sendAtomicChord(chord.modifierKeySyms, chord.mainKeySym)
                                desktopModifiers = desktopModifiers.consumeLatched()
                            }
                        }
                    }
                },
                enabled = desktop.desktopConnected,
                respectCutout = true,
                onOpenCustomize = {
                    if (desktop.desktopFullscreen) vm.setDesktopFullscreen(false)
                    onOpenExtraKeyEditor("desktop")
                },
                onCollapse = {
                    showExtraKeysBar = false
                    showIme = false
                    desktopModifiers = desktopModifiers.clearAll()
                    surfaceViewRef?.hideSoftKeyboard()
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .imePadding()
                    .onSizeChanged { extraKeysHeightPx = it.height }
                    .testTag("desktop_extra_keys_bar"),
            )
        }
    }
    }
}

private fun Context.findHostActivity(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return cur as? Activity
}
