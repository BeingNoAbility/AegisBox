package com.aegisbox.app.ui.workspace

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.ui.DesktopUiState
import com.aegisbox.app.ui.asString
import com.aegisbox.app.ui.theme.AegisTheme
import kotlin.math.roundToInt

@Composable
internal fun BoxScope.DesktopFpsOverlayPill(
    desktop: DesktopUiState,
) {
    if (!desktop.showFpsOverlay) return
    val semantic = AegisTheme.semantic
    val dotColor = if (desktop.desktopConnected) semantic.statusRunning else semantic.statusPaused
    val text = if (desktop.desktopConnected) {
        "${desktop.desktopFps} FPS · ${desktop.desktopWidth}×${desktop.desktopHeight}"
    } else {
        desktop.gpuTrackLabel.asString()
    }
    Row(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(10.dp)
            .testTag("desktop_fps_pill")
            .background(semantic.terminalCanvas.copy(alpha = 0.78f), RoundedCornerShape(999.dp))
            .border(1.dp, semantic.terminalInk.copy(alpha = 0.22f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            color = semantic.terminalInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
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
    val ballPx = with(density) { 46.dp.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val maxX = (containerWidthPx - ballPx - marginPx).coerceAtLeast(marginPx)
    val maxY = (containerHeightPx - ballPx - marginPx).coerceAtLeast(marginPx)

    var initialized by remember { mutableStateOf(false) }
    var offsetX by remember { mutableFloatStateOf(marginPx) }
    var offsetY by remember { mutableFloatStateOf(marginPx) }
    var menuExpanded by remember { mutableStateOf(false) }

    if (!initialized && containerWidthPx > 0f && containerHeightPx > 0f) {
        offsetX = maxX
        offsetY = (maxY * 0.72f).coerceIn(marginPx, maxY)
        initialized = true
    } else if (containerWidthPx > 0f && containerHeightPx > 0f) {
        offsetX = offsetX.coerceIn(marginPx, maxX)
        offsetY = offsetY.coerceIn(marginPx, maxY)
    }

    if (menuExpanded) {
        Card(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(horizontal = 14.dp, vertical = 14.dp)
                .widthIn(min = 240.dp, max = 310.dp)
                .testTag("desktop_hud_menu"),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow.copy(alpha = 0.95f)),
            border = BorderStroke(1.dp, cs.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.workspace_floating_controls),
                        color = cs.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.action_close),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable { menuExpanded = false },
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HudActionChip(
                        icon = if (desktop.desktopFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        label = stringResource(
                            if (desktop.desktopFullscreen) R.string.workspace_fullscreen_exit
                            else R.string.workspace_fullscreen_enter,
                        ),
                        accent = cs.primary,
                        onClick = {
                            onToggleFullscreen()
                            menuExpanded = false
                        },
                    )
                    HudActionChip(
                        icon = if (desktop.touchpadMode) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                        label = stringResource(
                            if (desktop.touchpadMode) R.string.workspace_trackpad_mode
                            else R.string.workspace_touch_mode,
                        ),
                        accent = if (desktop.touchpadMode) cs.primary else cs.onSurface,
                        onClick = onToggleTouchpad,
                    )
                    HudActionChip(
                        icon = Icons.Rounded.Speed,
                        label = stringResource(
                            if (desktop.showFpsOverlay) R.string.workspace_fps_hide
                            else R.string.workspace_fps_show,
                        ),
                        accent = if (desktop.showFpsOverlay) cs.primary else cs.onSurfaceVariant,
                        onClick = onToggleFps,
                    )
                    HudActionChip(
                        icon = Icons.Rounded.Keyboard,
                        label = stringResource(R.string.workspace_keyboard),
                        accent = if (showImeBar) cs.primary else cs.onSurface,
                        onClick = {
                            onToggleIme()
                            menuExpanded = false
                        },
                    )
                    HudActionChip(
                        icon = Icons.Rounded.ContentPaste,
                        label = stringResource(R.string.workspace_paste),
                        accent = cs.onSurface,
                        enabled = desktop.desktopConnected,
                        onClick = {
                            onPasteClipboard()
                            menuExpanded = false
                        },
                    )
                    HudActionChip(
                        icon = Icons.Rounded.Refresh,
                        label = stringResource(R.string.action_reconnect),
                        accent = cs.onSurfaceVariant,
                        onClick = {
                            onReconnect()
                            menuExpanded = false
                        },
                    )
                }

                Text(
                    text = stringResource(R.string.workspace_resolution),
                    color = cs.onSurfaceVariant,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    DesktopResolutionPreset.entries.forEach { preset ->
                        val selected = desktop.resolutionPreset == preset.id
                        OutlinedButton(
                            onClick = { onSelectPreset(preset.id) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            colors = if (selected) {
                                ButtonDefaults.outlinedButtonColors(
                                    containerColor = cs.primaryContainer,
                                )
                            } else {
                                ButtonDefaults.outlinedButtonColors()
                            },
                        ) {
                            Text(
                                text = preset.id.uppercase(),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                            )
                        }
                    }
                }

                desktop.externalMonitors.forEach { mon ->
                    val active = desktop.activeExternalDisplayId == mon.displayId
                    HudActionChip(
                        icon = Icons.Rounded.DesktopWindows,
                        label = if (active) {
                            stringResource(R.string.workspace_external_disconnect)
                        } else {
                            "${stringResource(R.string.workspace_external_display)} ${mon.width}×${mon.height}"
                        },
                        accent = if (active) semantic.statusPaused else cs.primary,
                        onClick = {
                            onToggleExternalMonitor(mon.displayId)
                            menuExpanded = false
                        },
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .size(46.dp)
            .testTag("desktop_floating_ball")
            .clip(CircleShape)
            .background(semantic.terminalCanvas.copy(alpha = 0.86f))
            .border(1.dp, semantic.terminalInk.copy(alpha = 0.28f), CircleShape)
            .pointerInput(maxX, maxY) {
                detectDragGestures(
                    onDragEnd = {
                        // Snap horizontally to nearest screen edge for clutter-free viewing
                        offsetX = if (offsetX + ballPx / 2f < containerWidthPx / 2f) marginPx else maxX
                    },
                ) { change, dragAmount ->
                    change.consume()
                    offsetX = (offsetX + dragAmount.x).coerceIn(marginPx, maxX)
                    offsetY = (offsetY + dragAmount.y).coerceIn(marginPx, maxY)
                }
            }
            .clickable { menuExpanded = !menuExpanded },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (menuExpanded) Icons.Rounded.Close else Icons.Rounded.Tune,
            contentDescription = stringResource(R.string.workspace_floating_controls),
            tint = semantic.terminalInk,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun HudActionChip(
    icon: ImageVector,
    label: String,
    accent: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
        Text(" $label", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
