package io.github.beingnoability.aegisbox.ui.workspace

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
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
    hudMenuExpanded: Boolean = false,
    onHudMenuExpandedChange: (Boolean) -> Unit = {},
    onOpenDesktopDisplaySettings: () -> Unit = {},
    onOpenUsbDevices: (Int) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val externalInput by vm.externalInputState.collectAsState()
    val usbState by vm.usbState.collectAsStateWithLifecycle()
    val isWindowFocused = LocalWindowInfo.current.isWindowFocused
    val context = LocalContext.current
    val density = LocalDensity.current
    val instId = desktop.desktopInstanceId?.takeIf { state.liveStatuses[it]?.state == "Running" }
        ?: state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    val activeCfg = state.configs.firstOrNull { it.id == (instId ?: desktop.desktopInstanceId) }
    val clipboardSyncEnabled = activeCfg?.clipboardSync == true
    val canToggleClipboardSync = activeCfg != null && !state.busy
    val canExchangeFiles = activeCfg != null && state.daemonConnected && !state.busy &&
        state.liveStatuses[activeCfg.id]?.state.equals("Running", ignoreCase = true)
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val effectiveFullscreenOrientation = desktop.sessionOrientationOverride
        ?: DesktopOrientationMode.fromId(state.desktopFullscreenOrientation, DesktopOrientationMode.LANDSCAPE)
    val latestFullscreenOrientation by rememberUpdatedState(effectiveFullscreenOrientation)
    val latestFullscreen by rememberUpdatedState(desktop.desktopFullscreen)
    val latestCanvas by rememberUpdatedState(DesktopCanvasOrientation.fromId(desktop.canvasOrientation))
    val latestCutoutSafeArea by rememberUpdatedState(desktop.cutoutSafeArea)
    val latestHudExpanded by rememberUpdatedState(hudMenuExpanded)
    val latestOnHudExpandedChange by rememberUpdatedState(onHudMenuExpandedChange)

    val hudStyle = remember(state.desktopHudStyle) { DesktopHudStyle.fromId(state.desktopHudStyle) }
    val quickActions = remember(state.desktopHudQuickActions) { state.resolvedDesktopHudQuickActions() }

    LaunchedEffect(desktop.cutoutSafeArea, configuration) {
        val (refLong, refShort) = resolveReferenceDisplayBounds(context, desktop.cutoutSafeArea)
        vm.updateReferenceDisplayBounds(refLong, refShort)
    }

    var showIme by remember { mutableStateOf(false) }
    var showExtraKeysBar by remember { mutableStateOf(false) }
    var desktopModifiers by remember { mutableStateOf(ExtraKeyModifiers()) }
    var showGestureGuide by remember { mutableStateOf(false) }
    var modeHintMode by remember { mutableStateOf<DesktopInputMode?>(null) }
    var longPressOriginPx by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var extraKeysHeightPx by remember { mutableIntStateOf(0) }
    var surfaceViewRef by remember { mutableStateOf<AegisDesktopSurfaceView?>(null) }
    var hiddenHintShownInSession by remember { mutableStateOf(false) }
    var showHiddenFullscreenHint by remember { mutableStateOf(false) }

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > 0
    var prevImeVisible by remember { mutableStateOf(false) }

    fun readAndroidClipboardText(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    LaunchedEffect(imeVisible) { if (prevImeVisible && !imeVisible) showIme = false; prevImeVisible = imeVisible }
    LaunchedEffect(modeHintMode) { if (modeHintMode != null) { delay(1500L); modeHintMode = null } }

    val showPreWarm = instId != null && desktop.desktopBootPhase != DesktopBootPhase.IDLE &&
        desktop.desktopBootPhase != DesktopBootPhase.READY

    var extInputHintResId by remember { mutableStateOf<Int?>(null) }
    var extInputHintToken by remember { mutableLongStateOf(0L) }
    var seenFirstHintEpoch by remember { mutableLongStateOf(externalInput.firstCaptureHintEpoch) }
    var seenHotkeyEpoch by remember { mutableLongStateOf(externalInput.releasedByHotkeyEpoch) }
    LaunchedEffect(isWindowFocused, hudMenuExpanded, showGestureGuide, showPreWarm, state.pendingShareBatch != null) {
        vm.updateExternalInputDesktopLease(
            hasWindowFocus = isWindowFocused,
            hudMenuExpanded = hudMenuExpanded,
            desktopModalOpen = showGestureGuide || showPreWarm || state.pendingShareBatch != null,
        )
    }
    LaunchedEffect(externalInput.grabbedMouse, surfaceViewRef) {
        surfaceViewRef?.setHideSystemCursor(externalInput.grabbedMouse)
    }
    LaunchedEffect(externalInput.firstCaptureHintEpoch) {
        val epoch = externalInput.firstCaptureHintEpoch
        if (epoch > seenFirstHintEpoch) {
            seenFirstHintEpoch = epoch
            if (externalInput.captureActive) {
                val token = ++extInputHintToken
                extInputHintResId = R.string.desktop_ext_input_capture_hint
                try {
                    delay(3200L)
                } finally {
                    if (extInputHintToken == token) extInputHintResId = null
                }
            }
        }
    }
    LaunchedEffect(externalInput.captureActive) {
        if (!externalInput.captureActive && extInputHintResId == R.string.desktop_ext_input_capture_hint) {
            extInputHintToken++
            extInputHintResId = null
        }
    }
    LaunchedEffect(externalInput.releasedByHotkeyEpoch) {
        val epoch = externalInput.releasedByHotkeyEpoch
        if (epoch > seenHotkeyEpoch) {
            seenHotkeyEpoch = epoch
            val token = ++extInputHintToken
            extInputHintResId = R.string.desktop_ext_input_released_hotkey
            try {
                delay(2400L)
            } finally {
                if (extInputHintToken == token) extInputHintResId = null
            }
        }
    }

    LaunchedEffect(desktop.desktopFullscreen, hudStyle, instId, showPreWarm) {
        if (instId != null && !showPreWarm && desktop.desktopFullscreen &&
            hudStyle == DesktopHudStyle.HIDDEN && !hiddenHintShownInSession
        ) {
            hiddenHintShownInSession = true
            showHiddenFullscreenHint = true
            delay(3000L)
            showHiddenFullscreenHint = false
        } else if (!desktop.desktopFullscreen || hudStyle != DesktopHudStyle.HIDDEN) {
            showHiddenFullscreenHint = false
        }
    }

    LaunchedEffect(
        imeBottomPx, extraKeysHeightPx, showIme, showExtraKeysBar, desktop.pointerY,
        desktop.desktopWidth, desktop.desktopHeight, desktop.surfaceViewWidth, desktop.surfaceViewHeight,
        desktop.viewportState.zoom, desktop.viewportState.panY,
    ) {
        val vw = desktop.surfaceViewWidth
        val vh = desktop.surfaceViewHeight
        if (vw <= 0 || vh <= 0) return@LaunchedEffect
        val barPx = if (showIme || imeVisible || showExtraKeysBar) extraKeysHeightPx else 0
        val obscuredPx = (imeBottomPx + barPx).toFloat()
        val pushY = if (obscuredPx > 0f && (imeVisible || showIme || showExtraKeysBar)) {
            ViewportTransform.computeImePushUpOffset(
                desktop.pointerY, desktop.desktopWidth, desktop.desktopHeight, vw, vh, desktop.viewportState, obscuredPx,
            )
        } else 0f
        if (abs(pushY - desktop.viewportState.imeOffsetY) > 1f) {
            vm.updateDesktopViewport(desktop.viewportState.copy(imeOffsetY = pushY))
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            surfaceViewRef?.setHideSystemCursor(false)
            surfaceViewRef?.keepScreenOn = false
            surfaceViewRef?.hideSoftKeyboard()
            if (vm.desktopState.value.activeExternalDisplayId == null) vm.detachDesktopSurface()
        }
    }

    if (showGestureGuide) DesktopGestureGuideDialog(onDismiss = { showGestureGuide = false })

    DesktopClipboardSyncEffect(
        desktopVisible = instId != null && desktop.desktopConnected,
        syncEnabled = clipboardSyncEnabled,
        remoteClipEvents = vm.remoteClipboardEvents,
        onActiveFocusChanged = { vm.onDesktopClipboardFocusChanged(it) },
        onAndroidClipInspect = { ts, s, t, a, r -> vm.onAndroidClipboardInspect(ts, s, t, a, r) },
        onAndroidClipWritten = { vm.onAndroidClipboardWritten(it) },
        resyncEpoch = desktop.clipboardResyncEpoch,
    )

    val shape = if (desktop.desktopFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(12.dp)
    val gestureConfig = remember(state) { state.toDesktopGestureConfig() }
    LaunchedEffect(gestureConfig.mode, gestureConfig.touchPinchMode) {
        val vp = vm.desktopState.value.viewportState
        if (gestureConfig.mode == DesktopInputMode.DIRECT_TOUCH &&
            gestureConfig.touchPinchMode == DesktopTouchPinchMode.MULTITOUCH &&
            (vp.isZoomed || vp.panX != 0f || vp.panY != 0f)
        ) {
            vm.updateDesktopViewport(vp.copy(zoom = 1f, panX = 0f, panY = 0f))
        }
    }
    LaunchedEffect(hudMenuExpanded) {
        if (hudMenuExpanded) vm.sendTouchCancelAll()
    }
    val desktopExtraKeys = remember(
        state.desktopExtraKeysJson, state.terminalExtraKeysJson, state.shareExtraKeysLayout,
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
            instId == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EmptyStateCard(
                    modifier = Modifier.padding(16.dp),
                    icon = Icons.Rounded.DesktopWindows,
                    title = stringResource(R.string.workspace_desktop),
                    body = stringResource(R.string.workspace_desktop_empty),
                )
            }
            desktop.activeExternalDisplayId != null -> ExternalMonitorTrackpadSurface(
                pointerX = desktop.pointerX, pointerY = desktop.pointerY,
                onRelativeMove = { dx, dy -> vm.sendPointerRelative(dx, dy) },
                onClick = { btn -> vm.sendPointerClick(btn) },
                externalInput = externalInput,
                onToggleExternalInputCapture = { vm.toggleExternalInputCapture() },
            )
            else -> {
                val surfaceMod = Modifier.fillMaxSize()
                    .let { if (desktop.cutoutSafeArea) it.windowInsetsPadding(WindowInsets.displayCutout) else it }
                    .testTag("desktop_surface_view")
                key(instId) {
                    AndroidView(
                        modifier = surfaceMod,
                        factory = { ctx ->
                            AegisDesktopSurfaceView(ctx).apply {
                                val surfaceView = this
                                keepScreenOn = desktop.keepScreenOn
                                surfaceViewRef = surfaceView
                                callbacks = createDesktopSurfaceCallbacks(
                                    ctx = ctx,
                                    surfaceView = surfaceView,
                                    instId = instId,
                                    vm = vm,
                                    latestCutoutSafeArea = { latestCutoutSafeArea },
                                    latestFullscreen = { latestFullscreen },
                                    latestCanvas = { latestCanvas },
                                    latestFullscreenOrientation = { latestFullscreenOrientation },
                                    onSummonHudAction = {
                                        vm.sendTouchCancelAll()
                                        latestOnHudExpandedChange(!latestHudExpanded)
                                    },
                                    onLongPressFeedbackAction = { sx, sy -> longPressOriginPx = sx to sy },
                                    modifiersProvider = { desktopModifiers },
                                    consumeLatchedModifiersAction = { desktopModifiers = desktopModifiers.consumeLatched() },
                                )
                            }
                        },
                        update = { view ->
                            surfaceViewRef = view
                            view.keepScreenOn = desktop.keepScreenOn
                            view.setHideSystemCursor(externalInput.grabbedMouse)
                            view.syncState(desktop.desktopWidth, desktop.desktopHeight, desktop.viewportState, gestureConfig, imeVisible)
                        },
                    )
                }
            }
        }

        if (instId != null) {
            DesktopPreWarmOverlay(
                visible = showPreWarm, desktop = desktop,
                onRetry = { vm.launchRealX11Desktop(instId) },
                onCancelInstall = { vm.cancelDesktopInstall(instId) },
                onFallbackOpenbox = { vm.fallbackDesktopToOpenbox(instId) },
                onOpenRawX11 = { vm.openRawX11Display(instId) },
            )
        }

        if (desktop.x11Booting && !showPreWarm) {
            LinearProgressIndicator(
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(3.dp),
                color = cs.primary, trackColor = semantic.terminalInk.copy(alpha = 0.14f),
            )
        }

        val firstExternalMonitor = desktop.externalMonitors.firstOrNull()
        val showExtInputBadge = instId != null && !showPreWarm && externalInput.hasExternalDevices
        DesktopTopStartBadges(
            externalMonitor = firstExternalMonitor,
            externalMonitorActive = firstExternalMonitor != null && desktop.activeExternalDisplayId == firstExternalMonitor.displayId,
            onToggleExternalMonitor = { firstExternalMonitor?.let { vm.toggleExternalMonitor(context, it.displayId) } },
            externalInput = externalInput,
            showExternalInputBadge = showExtInputBadge,
            onToggleExternalInputCapture = { vm.toggleExternalInputCapture() },
            modifier = Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                .padding(10.dp),
        )

        if (instId != null && !showPreWarm && (!desktop.desktopConnected || desktop.desktopBootPhase == DesktopBootPhase.IDLE) && !desktop.x11Booting) {
            Row(
                modifier = Modifier.align(Alignment.BottomStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Start))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val btnColors = ButtonDefaults.outlinedButtonColors(semantic.terminalCanvas.copy(alpha = 0.86f), semantic.terminalInk)
                val btnBorder = BorderStroke(0.75.dp, semantic.terminalBorder)
                OutlinedButton(onClick = { vm.reconnectDesktopPresenter() }, shape = RoundedCornerShape(AegisRadius.control), border = btnBorder, colors = btnColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text(stringResource(R.string.action_reconnect), fontSize = 12.sp)
                }
                OutlinedButton(onClick = { vm.launchRealX11Desktop(instId) }, shape = RoundedCornerShape(AegisRadius.control), border = btnBorder, colors = btnColors, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text(stringResource(R.string.workspace_start_desktop), fontSize = 12.sp)
                }
            }
        }

        if (instId != null && !showPreWarm) {
            DesktopLongPressRing(originPx = longPressOriginPx, onFinished = { longPressOriginPx = null })
            DesktopZoomResetPill(desktop.viewportState.zoom) {
                vm.updateDesktopViewport(desktop.viewportState.copy(zoom = 1f, panX = 0f, panY = 0f))
            }
            DesktopFpsOverlayPill(desktop = desktop)
            val extHudBridge = remember(externalInput, vm) {
                ExternalInputHudBridge(
                    externalInput = externalInput,
                    onToggleCapture = { vm.toggleExternalInputCapture() },
                )
            }
            val usbHudBridge = remember(usbState.devices, instId, onOpenUsbDevices) {
                UsbHudBridge(
                    eligibleCount = usbState.devices.size,
                    attachedCount = usbState.attachedCountFor(instId),
                    onOpenUsbDevices = { onOpenUsbDevices(instId) },
                )
            }
            CompositionLocalProvider(
                LocalExternalInputHudBridge provides extHudBridge,
                LocalUsbHudBridge provides usbHudBridge,
            ) {
                DesktopFloatingControlBall(
                    desktop = desktop, containerWidthPx = containerW, containerHeightPx = containerH,
                    showImeBar = showIme || imeVisible, showExtraKeysBar = showExtraKeysBar, landscapeLocked = isLandscape,
                    onToggleFullscreen = { vm.setDesktopFullscreen(!desktop.desktopFullscreen) },
                    onToggleRotate = {
                        if (!desktop.desktopFullscreen) {
                            val currentlyPortrait = if (desktop.desktopWidth > 0 && desktop.desktopHeight > 0) {
                                desktop.desktopWidth < desktop.desktopHeight
                            } else {
                                !isLandscape
                            }
                            vm.toggleDesktopCanvasOrientation(currentlyPortrait)
                        } else {
                            vm.setSessionOrientationOverride(if (isLandscape) DesktopOrientationMode.PORTRAIT else DesktopOrientationMode.LANDSCAPE)
                        }
                    },
                    onToggleTouchpad = { modeHintMode = vm.toggleDesktopInputMode() },
                    onSelectPreset = { vm.setDesktopAspectMode(it) },
                    onSelectAspectMode = { vm.setDesktopAspectMode(it) },
                    onSelectDisplayScale = { vm.setDesktopDisplayScale(it) },
                    onToggleFps = { vm.toggleFpsOverlay() },
                    onToggleIme = {
                        val next = !(showIme || imeVisible); showIme = next
                        if (next) { showExtraKeysBar = true; surfaceViewRef?.showSoftKeyboard() } else surfaceViewRef?.hideSoftKeyboard()
                    },
                    onToggleExtraKeys = {
                        showExtraKeysBar = !showExtraKeysBar
                        if (!showExtraKeysBar && (showIme || imeVisible)) { showIme = false; surfaceViewRef?.hideSoftKeyboard() }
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
                    clipboardSyncEnabled = clipboardSyncEnabled, canToggleClipboardSync = canToggleClipboardSync,
                    canExchangeFiles = canExchangeFiles,
                    onToggleClipboardSync = { activeCfg?.let { vm.updateInstanceClipboardSync(it.id, !it.clipboardSync) } },
                    onSendExchangeFile = { activeCfg?.let { exchangeActions.onSendFile(it.id) } },
                    onExportExchangeFile = { activeCfg?.let { exchangeActions.onExportFile(it.id) } },
                    hudStyle = hudStyle, anchorEdge = state.desktopHudAnchorEdge,
                    anchorYFraction = state.desktopHudAnchorYFraction, quickActions = quickActions,
                    menuExpanded = hudMenuExpanded, onMenuExpandedChange = onHudMenuExpandedChange,
                    onAnchorChanged = { edge, y -> vm.setDesktopHudAnchor(edge, y) },
                    onOpenDisplaySettings = {
                        if (desktop.desktopFullscreen) vm.setDesktopFullscreen(false)
                        onOpenDesktopDisplaySettings()
                    },
                )
            }
            DesktopModeHintPill(visible = modeHintMode != null, mode = modeHintMode ?: DesktopInputMode.fromId(desktop.inputMode))
            AnimatedVisibility(
                visible = extInputHintResId != null,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(220)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(top = 56.dp, start = 16.dp, end = 16.dp),
            ) {
                extInputHintResId?.let { resId ->
                    DesktopExternalInputHintPill(text = stringResource(resId))
                }
            }
            DesktopHiddenFullscreenHintPill(visible = showHiddenFullscreenHint)
        }

        if (instId != null && !showPreWarm && (showIme || imeVisible || showExtraKeysBar)) {
            AegisExtraKeysBar(
                layout = desktopExtraKeys, modifiers = desktopModifiers, onModifiersChange = { desktopModifiers = it },
                onKeyTriggered = { keyId ->
                    when (keyId) {
                        ExtraKeyId.PASTE -> vm.pasteClipboardToDesktop(readAndroidClipboardText())
                        ExtraKeyId.KEYBOARD -> {
                            val next = !(showIme || imeVisible); showIme = next
                            if (next) surfaceViewRef?.showSoftKeyboard() else surfaceViewRef?.hideSoftKeyboard()
                        }
                        else -> resolveDesktopX11Chord(keyId, desktopModifiers)?.let { chord ->
                            vm.sendAtomicChord(chord.modifierKeySyms, chord.mainKeySym)
                            desktopModifiers = desktopModifiers.consumeLatched()
                        }
                    }
                },
                enabled = desktop.desktopConnected, respectCutout = true,
                onOpenCustomize = { if (desktop.desktopFullscreen) vm.setDesktopFullscreen(false); onOpenExtraKeyEditor("desktop") },
                onCollapse = { showExtraKeysBar = false; showIme = false; desktopModifiers = desktopModifiers.clearAll(); surfaceViewRef?.hideSoftKeyboard() },
                modifier = Modifier.align(Alignment.BottomCenter).imePadding()
                    .onSizeChanged { extraKeysHeightPx = it.height }.testTag("desktop_extra_keys_bar"),
            )
        }
    }
    }
}

internal fun needsAxisFlip(w: Int, h: Int, mode: DesktopOrientationMode): Boolean =
    (mode == DesktopOrientationMode.LANDSCAPE && w < h) || (mode == DesktopOrientationMode.PORTRAIT && w > h)

internal fun shouldDeferSurfaceAttach(
    width: Int, height: Int, fullscreen: Boolean, canvas: DesktopCanvasOrientation, fullscreenOrientation: DesktopOrientationMode,
): Boolean = fullscreen && canvas == DesktopCanvasOrientation.MATCH_WINDOW && needsAxisFlip(width, height, fullscreenOrientation)

internal fun resolveReferenceDisplayBounds(context: Context, cutoutSafeArea: Boolean): Pair<Int, Int> {
    try {
        var cur: Context? = context
        while (cur is ContextWrapper && cur !is Activity) cur = cur.baseContext
        val activity = cur as? Activity
        if (activity?.isInMultiWindowMode == true) return 0 to 0
        val wm = activity?.windowManager ?: context.getSystemService(WindowManager::class.java)
        val maxMetrics = wm?.maximumWindowMetrics
        if (maxMetrics != null) {
            val maxW = maxMetrics.bounds.width(); val maxH = maxMetrics.bounds.height()
            val maxLong = maxOf(maxW, maxH); val maxShort = minOf(maxW, maxH)
            val curBounds = wm.currentWindowMetrics.bounds
            val curLong = maxOf(curBounds.width(), curBounds.height()); val curShort = minOf(curBounds.width(), curBounds.height())
            if (maxLong > 0 && maxShort > 0 && (curLong < (maxLong * 0.75).toInt() || curShort < (maxShort * 0.75).toInt())) return 0 to 0
            var w = maxW; var h = maxH
            if (cutoutSafeArea) {
                val cutout = maxMetrics.windowInsets.getInsets(android.view.WindowInsets.Type.displayCutout())
                w = (w - cutout.left - cutout.right).coerceAtLeast(0)
                h = (h - cutout.top - cutout.bottom).coerceAtLeast(0)
            }
            if (w > 0 && h > 0) return maxOf(w, h) to minOf(w, h)
        }
    } catch (_: Throwable) {
    }
    val dm = context.resources.displayMetrics
    val w = dm.widthPixels.coerceAtLeast(0); val h = dm.heightPixels.coerceAtLeast(0)
    return maxOf(w, h) to minOf(w, h)
}
