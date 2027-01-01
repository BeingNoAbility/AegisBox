package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private const val EDGE_TAB_AUTO_DIM_MS = 2500L
private const val FLOATING_BALL_AUTO_DIM_MS = 3000L

@Composable
internal fun BoxScope.DesktopFpsOverlayPill(desktop: DesktopUiState) {
    if (!desktop.showFpsOverlay) return
    val semantic = AegisTheme.semantic
    val dotColor = if (desktop.desktopConnected) semantic.statusRunning else semantic.statusPaused
    val text = if (desktop.desktopConnected) {
        "${desktop.desktopFps} fps · ${desktop.desktopWidth}×${desktop.desktopHeight}"
    } else {
        desktop.gpuTrackLabel.asString()
    }
    Row(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.End))
            .padding(10.dp)
            .testTag("desktop_fps_pill")
            .background(semantic.terminalCanvas.copy(alpha = 0.72f), RoundedCornerShape(AegisRadius.pill))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color = dotColor, size = 5.dp)
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
            color = semantic.terminalInk,
        )
    }
}

@Composable
internal fun BoxScope.DesktopHiddenFullscreenHintPill(visible: Boolean) {
    val semantic = AegisTheme.semantic
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(260)),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(bottom = 22.dp, start = 16.dp, end = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.desktop_hud_hidden_fullscreen_hint),
            style = MaterialTheme.typography.labelSmall,
            color = semantic.terminalInk,
            textAlign = TextAlign.Center,
            maxLines = 2,
            modifier = Modifier
                .widthIn(max = 380.dp)
                .background(semantic.terminalCanvas.copy(alpha = 0.90f), RoundedCornerShape(AegisRadius.card))
                .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.card))
                .padding(horizontal = 14.dp, vertical = 7.dp)
                .testTag("desktop_hud_hidden_fullscreen_hint"),
        )
    }
}

@Composable
internal fun BoxScope.DesktopFloatingControlBall(
    desktop: DesktopUiState,
    containerWidthPx: Float,
    containerHeightPx: Float,
    showImeBar: Boolean,
    onToggleFullscreen: () -> Unit,
    onToggleTouchpad: () -> Unit,
    onSelectPreset: (String) -> Unit,
    onToggleFps: () -> Unit,
    onToggleIme: () -> Unit,
    onPasteClipboard: () -> Unit,
    onToggleExternalMonitor: (Int) -> Unit,
    onReconnect: () -> Unit,
    landscapeLocked: Boolean = false,
    onToggleRotate: () -> Unit = {},
    showExtraKeysBar: Boolean = false,
    onToggleExtraKeys: () -> Unit = {},
    onSelectAspectMode: (String) -> Unit = onSelectPreset,
    onSelectDisplayScale: (String) -> Unit = {},
    onToggleCutoutSafeArea: () -> Unit = {},
    onOpenGestureGuide: () -> Unit = {},
    onOpenCustomizeKeys: () -> Unit = {},
    clipboardSyncEnabled: Boolean = false,
    canToggleClipboardSync: Boolean = false,
    canExchangeFiles: Boolean = false,
    onToggleClipboardSync: () -> Unit = {},
    onSendExchangeFile: () -> Unit = {},
    onExportExchangeFile: () -> Unit = {},
    hudStyle: DesktopHudStyle = DesktopHudStyle.EDGE_TAB,
    anchorEdge: String = DesktopHudPolicy.DEFAULT_ANCHOR_EDGE,
    anchorYFraction: Float = DesktopHudPolicy.DEFAULT_ANCHOR_Y_FRACTION,
    quickActions: List<DesktopHudActionId> = DesktopHudPolicy.DEFAULT_QUICK_ACTIONS,
    menuExpanded: Boolean? = null,
    onMenuExpandedChange: ((Boolean) -> Unit)? = null,
    onAnchorChanged: (edge: String, yFraction: Float) -> Unit = { _, _ -> },
    onOpenDisplaySettings: () -> Unit = {},
) {
    val semantic = AegisTheme.semantic
    val density = LocalDensity.current
    val layoutDir = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val cutout = WindowInsets.displayCutout
    val controlsCd = stringResource(R.string.workspace_floating_controls)

    val isEdgeTab = hudStyle == DesktopHudStyle.EDGE_TAB
    val handleW = if (isEdgeTab) 22.dp else 40.dp
    val handleH = if (isEdgeTab) 48.dp else 40.dp
    val handleWPx = with(density) { handleW.toPx() }
    val handleHPx = with(density) { handleH.toPx() }
    val sideMarginPx = with(density) { (if (isEdgeTab) 0.dp else 10.dp).toPx() }
    val vertMarginPx = with(density) { 8.dp.toPx() }
    val inwardOpenPx = with(density) { 24.dp.toPx() }
    val maxInwardVertPx = with(density) { 40.dp.toPx() }

    val fs = desktop.desktopFullscreen
    val minX = (sideMarginPx + if (fs) cutout.getLeft(density, layoutDir) else 0).coerceAtLeast(sideMarginPx)
    val maxX = (containerWidthPx - handleWPx - sideMarginPx - if (fs) cutout.getRight(density, layoutDir) else 0).coerceAtLeast(minX)
    val minY = (vertMarginPx + if (fs) cutout.getTop(density) else 0).coerceAtLeast(vertMarginPx)
    val safeMaxY = (containerHeightPx - handleHPx - vertMarginPx - if (fs) cutout.getBottom(density) else 0).coerceAtLeast(minY)

    var snappedRight by remember { mutableStateOf(DesktopHudPolicy.normalizeAnchorEdge(anchorEdge) != "left") }
    var yFraction by remember { mutableFloatStateOf(DesktopHudPolicy.normalizeAnchorY(anchorYFraction)) }
    var isDragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(maxX) }
    var dragY by remember { mutableFloatStateOf(minY) }
    var dragTotalX by remember { mutableFloatStateOf(0f) }
    var dragTotalY by remember { mutableFloatStateOf(0f) }
    var internalExpanded by remember { mutableStateOf(false) }
    var lastInteractionMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var dimmed by remember { mutableStateOf(false) }

    val effectiveExpanded = menuExpanded ?: internalExpanded
    fun setMenuExpanded(expanded: Boolean) { internalExpanded = expanded; onMenuExpandedChange?.invoke(expanded) }
    fun markInteracted() { dimmed = false; lastInteractionMs = System.currentTimeMillis() }

    LaunchedEffect(containerWidthPx, containerHeightPx) { isDragging = false }
    LaunchedEffect(anchorEdge, anchorYFraction) {
        if (!isDragging) {
            snappedRight = DesktopHudPolicy.normalizeAnchorEdge(anchorEdge) != "left"
            yFraction = DesktopHudPolicy.normalizeAnchorY(anchorYFraction)
        }
    }
    LaunchedEffect(lastInteractionMs, effectiveExpanded, isDragging, hudStyle) {
        dimmed = false
        if (!effectiveExpanded && !isDragging && hudStyle != DesktopHudStyle.HIDDEN) {
            delay(if (isEdgeTab) EDGE_TAB_AUTO_DIM_MS else FLOATING_BALL_AUTO_DIM_MS)
            dimmed = true
        }
    }

    val settledX = if (snappedRight) maxX else minX
    val settledY = (minY + (safeMaxY - minY) * yFraction.coerceIn(0f, 1f)).coerceIn(minY, safeMaxY)
    val displayX = if (isDragging) dragX.coerceIn(minX, maxX) else settledX
    val displayY = if (isDragging) dragY.coerceIn(minY, safeMaxY) else settledY

    AnimatedVisibility(
        visible = effectiveExpanded,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(140)),
        modifier = Modifier
            .align(if (snappedRight) Alignment.CenterEnd else Alignment.CenterStart)
            .windowInsetsPadding(WindowInsets.displayCutout),
    ) {
        DesktopControlPanel(
            desktop = desktop, showImeBar = showImeBar, onToggleFullscreen = onToggleFullscreen,
            onToggleTouchpad = onToggleTouchpad, onSelectPreset = onSelectPreset, onToggleFps = onToggleFps,
            onToggleIme = onToggleIme, onPasteClipboard = onPasteClipboard,
            onToggleExternalMonitor = onToggleExternalMonitor, onReconnect = onReconnect,
            onCollapse = { setMenuExpanded(false); markInteracted() },
            containerWidthPx = containerWidthPx, containerHeightPx = containerHeightPx,
            landscapeLocked = landscapeLocked, onToggleRotate = onToggleRotate,
            showExtraKeysBar = showExtraKeysBar, onToggleExtraKeys = onToggleExtraKeys,
            onSelectAspectMode = onSelectAspectMode, onSelectDisplayScale = onSelectDisplayScale,
            onToggleCutoutSafeArea = onToggleCutoutSafeArea, onOpenGestureGuide = onOpenGestureGuide,
            onOpenCustomizeKeys = onOpenCustomizeKeys, clipboardSyncEnabled = clipboardSyncEnabled,
            canToggleClipboardSync = canToggleClipboardSync, canExchangeFiles = canExchangeFiles,
            onToggleClipboardSync = onToggleClipboardSync, onSendExchangeFile = onSendExchangeFile,
            onExportExchangeFile = onExportExchangeFile, onInteracted = ::markInteracted,
            quickActions = quickActions, onOpenDisplaySettings = onOpenDisplaySettings,
        )
    }

    if (effectiveExpanded || hudStyle == DesktopHudStyle.HIDDEN) return

    val dragModifier = Modifier.pointerInput(containerWidthPx, minX, maxX, minY, safeMaxY, snappedRight, isEdgeTab) {
        detectDragGestures(
            onDragStart = {
                isDragging = true
                dragX = if (snappedRight) maxX else minX
                dragY = (minY + (safeMaxY - minY) * yFraction.coerceIn(0f, 1f)).coerceIn(minY, safeMaxY)
                dragTotalX = 0f; dragTotalY = 0f
                markInteracted()
            },
            onDragEnd = {
                val nextRight = (dragX + handleWPx / 2f) >= (containerWidthPx / 2f)
                val inwardDx = if (snappedRight) -dragTotalX else dragTotalX
                val isInwardOpen = isEdgeTab && inwardDx >= inwardOpenPx &&
                    abs(dragTotalY) < maxInwardVertPx && nextRight == snappedRight
                isDragging = false
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (isInwardOpen) {
                    setMenuExpanded(true)
                } else {
                    val nextY = DesktopHudPolicy.normalizeAnchorY((dragY - minY) / (safeMaxY - minY).coerceAtLeast(1f))
                    snappedRight = nextRight; yFraction = nextY
                    onAnchorChanged(if (nextRight) "right" else "left", nextY)
                }
                markInteracted()
            },
            onDragCancel = { isDragging = false; markInteracted() },
        ) { change, dragAmount ->
            change.consume()
            dragTotalX += dragAmount.x; dragTotalY += dragAmount.y
            dragX = (dragX + dragAmount.x).coerceIn(minX, maxX)
            dragY = (dragY + dragAmount.y).coerceIn(minY, safeMaxY)
        }
    }

    if (isEdgeTab) {
        val pillAlpha by animateFloatAsState(if (dimmed && !isDragging) 0.48f else 1.0f, tween(280), label = "edge_pill_alpha")
        val pillWidth by animateDpAsState(if (dimmed && !isDragging) 8.dp else 14.dp, tween(260), label = "edge_pill_width")
        val visualRight = if (isDragging) (dragX + handleWPx / 2f) >= (containerWidthPx / 2f) else snappedRight
        val pillShape = if (visualRight) RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp)
        else RoundedCornerShape(topEnd = 10.dp, bottomEnd = 10.dp)

        Box(
            modifier = Modifier
                .offset { IntOffset(displayX.roundToInt(), displayY.roundToInt()) }
                .size(width = handleW, height = handleH)
                .systemGestureExclusion()
                .testTag("desktop_floating_ball")
                .semantics { contentDescription = controlsCd }
                .then(dragModifier)
                .clickable(role = Role.Button) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    setMenuExpanded(true); markInteracted()
                },
            contentAlignment = if (visualRight) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .alpha(pillAlpha)
                    .size(width = pillWidth, height = handleH)
                    .clip(pillShape)
                    .background(semantic.terminalCanvas.copy(alpha = 0.88f))
                    .border(0.75.dp, semantic.terminalBorder, pillShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 2.5.dp, height = 20.dp)
                        .clip(RoundedCornerShape(AegisRadius.pill))
                        .background(semantic.terminalInk.copy(alpha = 0.72f)),
                )
            }
        }
    } else {
        val ballAlpha by animateFloatAsState(if (dimmed && !isDragging) 0.35f else 1.0f, tween(320), label = "floating_ball_alpha")
        Box(
            modifier = Modifier
                .offset { IntOffset(displayX.roundToInt(), displayY.roundToInt()) }
                .alpha(ballAlpha)
                .size(40.dp)
                .testTag("desktop_floating_ball")
                .clip(CircleShape)
                .background(semantic.terminalCanvas.copy(alpha = 0.86f))
                .border(0.75.dp, semantic.terminalBorder, CircleShape)
                .then(dragModifier)
                .clickable(role = Role.Button) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    setMenuExpanded(true); markInteracted()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Tune, contentDescription = controlsCd, tint = semantic.terminalInk, modifier = Modifier.size(19.dp))
        }
    }
}
