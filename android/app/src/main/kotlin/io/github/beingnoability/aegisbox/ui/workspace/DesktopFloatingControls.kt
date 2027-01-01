package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val FLOATING_BALL_AUTO_DIM_MS = 3000L

@Composable
internal fun BoxScope.DesktopFpsOverlayPill(
    desktop: DesktopUiState,
) {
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
) {
    val semantic = AegisTheme.semantic
    val density = LocalDensity.current
    val layoutDir = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val cutout = WindowInsets.displayCutout
    val ballPx = with(density) { 46.dp.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val bottomSafePx = with(density) { 56.dp.toPx() }
    val minX = (marginPx + if (desktop.desktopFullscreen) cutout.getLeft(density, layoutDir).toFloat() else 0f).coerceAtLeast(marginPx)
    val maxX = (containerWidthPx - ballPx - marginPx - if (desktop.desktopFullscreen) cutout.getRight(density, layoutDir).toFloat() else 0f).coerceAtLeast(minX)
    val minY = (marginPx + if (desktop.desktopFullscreen) cutout.getTop(density).toFloat() else 0f).coerceAtLeast(marginPx)
    val safeMaxY = (containerHeightPx - ballPx - bottomSafePx - if (desktop.desktopFullscreen) cutout.getBottom(density).toFloat() else 0f).coerceAtLeast(minY)

    var snappedRight by remember { mutableStateOf(true) }
    var yFraction by remember { mutableFloatStateOf(0.42f) }
    var isDragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(minX) }
    var dragY by remember { mutableFloatStateOf(minY) }
    var menuExpanded by remember { mutableStateOf(false) }
    var lastInteractionMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var dimmed by remember { mutableStateOf(false) }

    fun markInteracted() {
        dimmed = false
        lastInteractionMs = System.currentTimeMillis()
    }

    LaunchedEffect(containerWidthPx, containerHeightPx) { isDragging = false }
    LaunchedEffect(lastInteractionMs, menuExpanded) {
        dimmed = false
        if (!menuExpanded) {
            delay(FLOATING_BALL_AUTO_DIM_MS)
            dimmed = true
        }
    }

    val ballAlpha by animateFloatAsState(
        targetValue = if (dimmed && !menuExpanded) 0.40f else 1.0f,
        animationSpec = tween(durationMillis = 320),
        label = "floating_ball_alpha",
    )

    val settledX = if (snappedRight) maxX else minX
    val settledY = (minY + (safeMaxY - minY) * yFraction.coerceIn(0f, 1f)).coerceIn(minY, safeMaxY)
    val displayX = if (isDragging) dragX.coerceIn(minX, maxX) else settledX
    val displayY = if (isDragging) dragY.coerceIn(minY, safeMaxY) else settledY

    AnimatedVisibility(
        visible = menuExpanded,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(140)),
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .windowInsetsPadding(WindowInsets.displayCutout),
    ) {
        DesktopControlPanel(
            desktop = desktop, showImeBar = showImeBar,
            onToggleFullscreen = onToggleFullscreen, onToggleTouchpad = onToggleTouchpad,
            onSelectPreset = onSelectPreset, onToggleFps = onToggleFps, onToggleIme = onToggleIme,
            onPasteClipboard = onPasteClipboard, onToggleExternalMonitor = onToggleExternalMonitor,
            onReconnect = onReconnect, onCollapse = { menuExpanded = false; markInteracted() },
            containerWidthPx = containerWidthPx, containerHeightPx = containerHeightPx,
            landscapeLocked = landscapeLocked, onToggleRotate = onToggleRotate,
            showExtraKeysBar = showExtraKeysBar, onToggleExtraKeys = onToggleExtraKeys,
            onSelectAspectMode = onSelectAspectMode, onSelectDisplayScale = onSelectDisplayScale,
            onToggleCutoutSafeArea = onToggleCutoutSafeArea, onOpenGestureGuide = onOpenGestureGuide,
            onOpenCustomizeKeys = onOpenCustomizeKeys, clipboardSyncEnabled = clipboardSyncEnabled,
            canToggleClipboardSync = canToggleClipboardSync, canExchangeFiles = canExchangeFiles,
            onToggleClipboardSync = onToggleClipboardSync, onSendExchangeFile = onSendExchangeFile,
            onExportExchangeFile = onExportExchangeFile, onInteracted = ::markInteracted,
        )
    }

    if (!menuExpanded) {
        Box(
            modifier = Modifier
                .offset { IntOffset(displayX.roundToInt(), displayY.roundToInt()) }
                .alpha(ballAlpha)
                .size(46.dp)
                .testTag("desktop_floating_ball")
                .clip(CircleShape)
                .background(semantic.terminalCanvas.copy(alpha = 0.86f))
                .border(0.75.dp, semantic.terminalBorder, CircleShape)
                .pointerInput(containerWidthPx, minX, maxX, minY, safeMaxY) {
                    detectDragGestures(
                        onDragStart = {
                            isDragging = true
                            dragX = if (snappedRight) maxX else minX
                            dragY = (minY + (safeMaxY - minY) * yFraction.coerceIn(0f, 1f)).coerceIn(minY, safeMaxY)
                            markInteracted()
                        },
                        onDragEnd = {
                            snappedRight = (dragX + ballPx / 2f) >= (containerWidthPx / 2f)
                            val spanY = (safeMaxY - minY).coerceAtLeast(1f)
                            yFraction = ((dragY - minY) / spanY).coerceIn(0f, 1f)
                            isDragging = false
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            markInteracted()
                        },
                        onDragCancel = { isDragging = false; markInteracted() },
                    ) { change, dragAmount ->
                        change.consume()
                        dragX = (dragX + dragAmount.x).coerceIn(minX, maxX)
                        dragY = (dragY + dragAmount.y).coerceIn(minY, safeMaxY)
                    }
                }
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    menuExpanded = true
                    markInteracted()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = stringResource(R.string.workspace_floating_controls),
                tint = semantic.terminalInk,
                modifier = Modifier.size(21.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopControlPanel(
    desktop: DesktopUiState,
    showImeBar: Boolean,
    onToggleFullscreen: () -> Unit,
    onToggleTouchpad: () -> Unit,
    onSelectPreset: (String) -> Unit,
    onToggleFps: () -> Unit,
    onToggleIme: () -> Unit,
    onPasteClipboard: () -> Unit,
    onToggleExternalMonitor: (Int) -> Unit,
    onReconnect: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    containerWidthPx: Float = 1280f,
    containerHeightPx: Float = 720f,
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
    onInteracted: () -> Unit = {},
) {
    val semantic = AegisTheme.semantic
    val isTrackpad = DesktopInputMode.fromId(desktop.inputMode) == DesktopInputMode.TRACKPAD
    val refViewW = desktop.surfaceViewWidth.takeIf { it > 0 } ?: containerWidthPx.roundToInt().coerceAtLeast(1280)
    val refViewH = desktop.surfaceViewHeight.takeIf { it > 0 } ?: containerHeightPx.roundToInt().coerceAtLeast(720)
    val curAspect = DesktopAspectMode.fromId(desktop.aspectMode)
    val curScale = DesktopDisplayScale.fromId(desktop.displayScale)
    val curCanvas = DesktopCanvasOrientation.fromId(desktop.canvasOrientation)
    val refLong = desktop.refDisplayLongPx
    val refShort = desktop.refDisplayShortPx
    val previewTarget = DesktopResolutionPolicy.computeScaledResolution(
        refViewW, refViewH, curAspect, curScale, desktop.activeExternalDisplayId != null, curCanvas, refLong, refShort,
    )

    Card(
        modifier = modifier
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .widthIn(min = 256.dp, max = 328.dp)
            .heightIn(max = 640.dp)
            .testTag("desktop_hud_menu"),
        shape = RoundedCornerShape(AegisRadius.card),
        colors = CardDefaults.cardColors(containerColor = semantic.terminalCanvas.copy(alpha = 0.98f)),
        border = BorderStroke(0.75.dp, semantic.terminalBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.workspace_floating_controls),
                    color = semantic.terminalInk,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close),
                    tint = semantic.terminalInk.copy(alpha = 0.65f),
                    modifier = Modifier.size(20.dp).clickable { onCollapse() },
                )
            }

            // Display & Input controls
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HudActionPill(
                    if (desktop.desktopFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                    stringResource(if (desktop.desktopFullscreen) R.string.workspace_fullscreen_exit else R.string.workspace_fullscreen_enter),
                    desktop.desktopFullscreen,
                ) { onToggleFullscreen(); onCollapse() }
                HudActionPill(
                    icon = Icons.Rounded.ScreenRotation,
                    label = stringResource(
                        if (desktop.desktopFullscreen) R.string.desktop_ctrl_rotate_screen else R.string.desktop_ctrl_rotate_canvas,
                    ),
                    active = if (desktop.desktopFullscreen) landscapeLocked else curCanvas == DesktopCanvasOrientation.LANDSCAPE,
                    tag = "desktop_hud_rotate",
                ) { onToggleRotate(); onCollapse() }
                HudActionPill(
                    if (isTrackpad) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                    stringResource(if (isTrackpad) R.string.workspace_trackpad_mode else R.string.workspace_touch_mode),
                    isTrackpad, tag = "desktop_hud_input_mode",
                ) { onToggleTouchpad(); onInteracted() }
                HudActionPill(Icons.Rounded.Keyboard, stringResource(R.string.workspace_keyboard), showImeBar, tag = "desktop_hud_keyboard") {
                    onToggleIme(); onCollapse()
                }
                HudActionPill(Icons.Rounded.KeyboardCommandKey, stringResource(R.string.desktop_hud_extra_keys), showExtraKeysBar, tag = "desktop_hud_extra_keys") {
                    onToggleExtraKeys(); onCollapse()
                }
                HudActionPill(
                    Icons.Rounded.Speed,
                    stringResource(if (desktop.showFpsOverlay) R.string.workspace_fps_hide else R.string.workspace_fps_show),
                    desktop.showFpsOverlay,
                ) { onToggleFps(); onInteracted() }
                HudActionPill(Icons.AutoMirrored.Rounded.HelpOutline, stringResource(R.string.desktop_gesture_guide_btn), false, tag = "desktop_gesture_guide_btn") {
                    onOpenGestureGuide(); onCollapse()
                }
                HudActionPill(Icons.Rounded.CropFree, stringResource(R.string.desktop_avoid_cutout), desktop.cutoutSafeArea, tag = "desktop_cutout_toggle") {
                    onToggleCutoutSafeArea(); onInteracted()
                }
                HudActionPill(Icons.Rounded.Tune, stringResource(R.string.desktop_customize_keys), false, tag = "desktop_customize_keys_btn") {
                    onOpenCustomizeKeys(); onCollapse()
                }
                HudActionPill(Icons.Rounded.Refresh, stringResource(R.string.action_reconnect), false) {
                    onReconnect(); onCollapse()
                }
            }

            // Clipboard & Files transfer section
            Text(
                text = stringResource(R.string.desktop_hud_section_transfer),
                color = semantic.terminalInk.copy(alpha = 0.62f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.testTag("desktop_hud_section_transfer"),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HudActionPill(
                    Icons.Rounded.ContentPaste, stringResource(R.string.workspace_paste),
                    active = false, enabled = desktop.desktopConnected, tag = "desktop_hud_paste",
                ) { onPasteClipboard(); onCollapse() }
                HudActionPill(
                    Icons.Rounded.Sync, stringResource(R.string.desktop_hud_clipboard_sync),
                    active = clipboardSyncEnabled, enabled = canToggleClipboardSync, tag = "desktop_hud_clipboard_sync",
                ) { onToggleClipboardSync(); onInteracted() }
                HudActionPill(
                    Icons.Rounded.FileUpload, stringResource(R.string.desktop_hud_exchange_send),
                    active = false, enabled = canExchangeFiles, tag = "desktop_hud_exchange_send",
                ) { onCollapse(); onSendExchangeFile() }
                HudActionPill(
                    Icons.Rounded.FileDownload, stringResource(R.string.desktop_hud_exchange_export),
                    active = false, enabled = canExchangeFiles, tag = "desktop_hud_exchange_export",
                ) { onCollapse(); onExportExchangeFile() }
            }

            // Orthogonal Aspect Mode
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.desktop_aspect_mode_label),
                    color = semantic.terminalInk.copy(alpha = 0.62f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "${previewTarget.width}×${previewTarget.height}",
                    style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
                    color = semantic.terminalInk.copy(alpha = 0.84f),
                    modifier = Modifier.testTag("desktop_hud_computed_res"),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val aspectEntries = listOf(
                    DesktopAspectMode.AUTO_FIT to stringResource(R.string.desktop_aspect_auto_fit),
                    DesktopAspectMode.FIXED_720P to stringResource(R.string.desktop_aspect_720p),
                    DesktopAspectMode.FIXED_1080P to stringResource(R.string.desktop_aspect_1080p),
                )
                aspectEntries.forEach { (mode, label) ->
                    val selected = curAspect == mode
                    HudChipButton(
                        label = label,
                        selected = selected,
                        tag = "desktop_aspect_${mode.id}",
                        onClick = { onSelectAspectMode(mode.id); onInteracted() },
                    )
                }
            }

            // Orthogonal Display Scale (effective in Auto Fit on phone/tablet)
            if (curAspect == DesktopAspectMode.AUTO_FIT && desktop.activeExternalDisplayId == null) {
                Text(
                    text = stringResource(R.string.desktop_scale_label),
                    color = semantic.terminalInk.copy(alpha = 0.62f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DesktopDisplayScale.entries.forEach { scale ->
                        val selected = curScale == scale
                        val t = DesktopResolutionPolicy.computeScaledResolution(
                            refViewW, refViewH, DesktopAspectMode.AUTO_FIT, scale, false, curCanvas, refLong, refShort,
                        )
                        HudChipButton(
                            label = "${scale.id}% · ${t.width}×${t.height}",
                            selected = selected,
                            tag = "desktop_scale_${scale.id}",
                            onClick = { onSelectDisplayScale(scale.id); onInteracted() },
                        )
                    }
                }
            }

            desktop.externalMonitors.forEach { mon ->
                val active = desktop.activeExternalDisplayId == mon.displayId
                HudActionPill(
                    icon = Icons.Rounded.DesktopWindows,
                    label = if (active) {
                        stringResource(R.string.workspace_external_disconnect)
                    } else {
                        "${stringResource(R.string.workspace_external_display)} ${mon.width}×${mon.height}"
                    },
                    active = active,
                    onClick = { onToggleExternalMonitor(mon.displayId); onCollapse() },
                )
            }
        }
    }
}

@Composable
private fun HudChipButton(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.testTag(tag),
        shape = RoundedCornerShape(AegisRadius.pill),
        border = BorderStroke(0.75.dp, if (selected) cs.primary else Color.Transparent),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) cs.primary else semantic.terminalInk.copy(alpha = 0.08f),
            contentColor = if (selected) cs.onPrimary else semantic.terminalInk,
        ),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HudActionPill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    tag: String? = null,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val container = if (active) cs.primary else semantic.terminalInk.copy(alpha = 0.08f)
    val content = if (active) cs.onPrimary else semantic.terminalInk
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
        shape = RoundedCornerShape(AegisRadius.pill),
        border = BorderStroke(0.75.dp, if (active) cs.primary else Color.Transparent),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = semantic.terminalInk.copy(alpha = 0.04f),
            disabledContentColor = semantic.terminalInk.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
        Text(
            text = " $label",
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
