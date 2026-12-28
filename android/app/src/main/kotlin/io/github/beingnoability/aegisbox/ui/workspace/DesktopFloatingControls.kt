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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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

@OptIn(ExperimentalLayoutApi::class)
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
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val ballPx = with(density) { 46.dp.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val maxX = (containerWidthPx - ballPx - marginPx).coerceAtLeast(marginPx)
    val maxY = (containerHeightPx - ballPx - marginPx).coerceAtLeast(marginPx)

    var initialized by remember { mutableStateOf(false) }
    var offsetX by remember { mutableFloatStateOf(marginPx) }
    var offsetY by remember { mutableFloatStateOf(marginPx) }
    var menuExpanded by remember { mutableStateOf(false) }
    var lastInteractionMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var dimmed by remember { mutableStateOf(false) }

    fun markInteracted() {
        dimmed = false
        lastInteractionMs = System.currentTimeMillis()
    }

    LaunchedEffect(lastInteractionMs, menuExpanded) {
        if (menuExpanded) {
            dimmed = false
        } else {
            dimmed = false
            delay(FLOATING_BALL_AUTO_DIM_MS)
            dimmed = true
        }
    }

    val ballAlpha by animateFloatAsState(
        targetValue = if (dimmed && !menuExpanded) 0.40f else 1.0f,
        animationSpec = tween(durationMillis = 320),
        label = "floating_ball_alpha",
    )

    if (!initialized && containerWidthPx > 0f && containerHeightPx > 0f) {
        offsetX = maxX
        offsetY = (maxY * 0.72f).coerceIn(marginPx, maxY)
        initialized = true
    } else if (containerWidthPx > 0f && containerHeightPx > 0f) {
        offsetX = offsetX.coerceIn(marginPx, maxX)
        offsetY = offsetY.coerceIn(marginPx, maxY)
    }

    AnimatedVisibility(
        visible = menuExpanded,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(140)),
        modifier = Modifier.align(Alignment.CenterEnd),
    ) {
        Card(
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 14.dp)
                .widthIn(min = 248.dp, max = 312.dp)
                .testTag("desktop_hud_menu"),
            shape = RoundedCornerShape(AegisRadius.card),
            colors = CardDefaults.cardColors(containerColor = semantic.terminalCanvas.copy(alpha = 0.94f)),
            border = BorderStroke(0.75.dp, semantic.terminalBorder),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.action_close),
                        tint = semantic.terminalInk.copy(alpha = 0.65f),
                        modifier = Modifier
                            .size(20.dp)
                            .clickable {
                                menuExpanded = false
                                markInteracted()
                            },
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HudActionPill(
                        icon = if (desktop.desktopFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        label = stringResource(
                            if (desktop.desktopFullscreen) R.string.workspace_fullscreen_exit
                            else R.string.workspace_fullscreen_enter,
                        ),
                        active = desktop.desktopFullscreen,
                        onClick = {
                            onToggleFullscreen()
                            menuExpanded = false
                            markInteracted()
                        },
                    )
                    HudActionPill(
                        icon = if (desktop.touchpadMode) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                        label = stringResource(
                            if (desktop.touchpadMode) R.string.workspace_trackpad_mode
                            else R.string.workspace_touch_mode,
                        ),
                        active = desktop.touchpadMode,
                        onClick = {
                            onToggleTouchpad()
                            markInteracted()
                        },
                    )
                    HudActionPill(
                        icon = Icons.Rounded.Speed,
                        label = stringResource(
                            if (desktop.showFpsOverlay) R.string.workspace_fps_hide
                            else R.string.workspace_fps_show,
                        ),
                        active = desktop.showFpsOverlay,
                        onClick = {
                            onToggleFps()
                            markInteracted()
                        },
                    )
                    HudActionPill(
                        icon = Icons.Rounded.Keyboard,
                        label = stringResource(R.string.workspace_keyboard),
                        active = showImeBar,
                        onClick = {
                            onToggleIme()
                            menuExpanded = false
                            markInteracted()
                        },
                    )
                    HudActionPill(
                        icon = Icons.Rounded.ContentPaste,
                        label = stringResource(R.string.workspace_paste),
                        active = false,
                        enabled = desktop.desktopConnected,
                        onClick = {
                            onPasteClipboard()
                            menuExpanded = false
                            markInteracted()
                        },
                    )
                    HudActionPill(
                        icon = Icons.Rounded.Refresh,
                        label = stringResource(R.string.action_reconnect),
                        active = false,
                        onClick = {
                            onReconnect()
                            menuExpanded = false
                            markInteracted()
                        },
                    )
                }

                Text(
                    text = stringResource(R.string.workspace_resolution),
                    color = semantic.terminalInk.copy(alpha = 0.60f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DesktopResolutionPreset.entries.forEach { preset ->
                        val selected = desktop.resolutionPreset == preset.id
                        OutlinedButton(
                            onClick = {
                                onSelectPreset(preset.id)
                                markInteracted()
                            },
                            shape = RoundedCornerShape(AegisRadius.pill),
                            border = BorderStroke(0.75.dp, if (selected) cs.primary else Color.Transparent),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) cs.primary else semantic.terminalInk.copy(alpha = 0.08f),
                                contentColor = if (selected) cs.onPrimary else semantic.terminalInk,
                            ),
                        ) {
                            Text(
                                text = preset.id.uppercase(),
                                style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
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
                        onClick = {
                            onToggleExternalMonitor(mon.displayId)
                            menuExpanded = false
                            markInteracted()
                        },
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .alpha(ballAlpha)
            .size(46.dp)
            .testTag("desktop_floating_ball")
            .clip(CircleShape)
            .background(semantic.terminalCanvas.copy(alpha = 0.86f))
            .border(0.75.dp, semantic.terminalBorder, CircleShape)
            .pointerInput(maxX, maxY) {
                detectDragGestures(
                    onDragStart = { markInteracted() },
                    onDragEnd = {
                        offsetX = if (offsetX + ballPx / 2f < containerWidthPx / 2f) marginPx else maxX
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        markInteracted()
                    },
                    onDragCancel = { markInteracted() },
                ) { change, dragAmount ->
                    change.consume()
                    offsetX = (offsetX + dragAmount.x).coerceIn(marginPx, maxX)
                    offsetY = (offsetY + dragAmount.y).coerceIn(marginPx, maxY)
                }
            }
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                menuExpanded = !menuExpanded
                markInteracted()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (menuExpanded) Icons.Rounded.Close else Icons.Rounded.Tune,
            contentDescription = stringResource(R.string.workspace_floating_controls),
            tint = semantic.terminalInk,
            modifier = Modifier.size(21.dp),
        )
    }
}

@Composable
private fun HudActionPill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val container = if (active) cs.primary else semantic.terminalInk.copy(alpha = 0.08f)
    val content = if (active) cs.onPrimary else semantic.terminalInk
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(AegisRadius.pill),
        border = BorderStroke(0.75.dp, if (active) cs.primary else Color.Transparent),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = semantic.terminalInk.copy(alpha = 0.04f),
            disabledContentColor = semantic.terminalInk.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
        Text(" $label", fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
