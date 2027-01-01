package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.ExternalMonitorInfo
import io.github.beingnoability.aegisbox.ui.ExternalInputUiState
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import java.util.Locale

@Composable
internal fun BoxScope.DesktopZoomResetPill(
    zoom: Float,
    onReset: () -> Unit,
) {
    if (zoom <= DesktopViewportState.ZOOM_EPSILON) return
    val semantic = AegisTheme.semantic
    val label = String.format(Locale.US, "%.1fx", zoom)
    OutlinedButton(
        onClick = onReset,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(top = 10.dp)
            .testTag("desktop_zoom_reset_pill"),
        shape = RoundedCornerShape(AegisRadius.pill),
        border = BorderStroke(0.75.dp, semantic.terminalBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = semantic.terminalCanvas.copy(alpha = 0.86f),
            contentColor = semantic.terminalInk,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Text(
            text = "$label · ${stringResource(R.string.desktop_zoom_reset)}",
            style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun BoxScope.DesktopModeHintPill(
    visible: Boolean,
    mode: DesktopInputMode,
) {
    val semantic = AegisTheme.semantic
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(220)),
        modifier = Modifier
            .align(Alignment.TopCenter)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(top = 52.dp, start = 16.dp, end = 16.dp),
    ) {
        val textRes = if (mode == DesktopInputMode.TRACKPAD) {
            R.string.desktop_mode_hint_trackpad
        } else {
            R.string.desktop_mode_hint_direct
        }
        Text(
            text = stringResource(textRes),
            style = MaterialTheme.typography.labelSmall,
            color = semantic.terminalInk,
            textAlign = TextAlign.Center,
            maxLines = 2,
            modifier = Modifier
                .widthIn(max = 360.dp)
                .background(semantic.terminalCanvas.copy(alpha = 0.92f), RoundedCornerShape(AegisRadius.card))
                .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.card))
                .padding(horizontal = 14.dp, vertical = 7.dp)
                .testTag("desktop_mode_hint_pill"),
        )
    }
}

@Composable
internal fun BoxScope.DesktopLongPressRing(
    originPx: Pair<Float, Float>?,
    onFinished: () -> Unit,
) {
    if (originPx == null) return
    val semantic = AegisTheme.semantic
    val progress = remember(originPx) { Animatable(0f) }
    LaunchedEffect(originPx) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = tween(durationMillis = 260))
        onFinished()
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        val p = progress.value
        val radius = 14.dp.toPx() + 26.dp.toPx() * p
        val alpha = (1f - p).coerceIn(0f, 1f) * 0.75f
        drawCircle(
            color = semantic.terminalInk.copy(alpha = alpha),
            radius = radius,
            center = Offset(originPx.first, originPx.second),
            style = Stroke(width = 1.75.dp.toPx()),
        )
    }
}

@Composable
internal fun DesktopGestureGuideDialog(
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        modifier = Modifier.testTag("desktop_gesture_guide_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = {
            Text(
                text = stringResource(R.string.desktop_gesture_guide_title),
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GestureGuideSection(
                    title = stringResource(R.string.desktop_guide_trackpad_title),
                    rows = listOf(
                        stringResource(R.string.desktop_guide_1f_slide) to stringResource(R.string.desktop_guide_trackpad_slide),
                        stringResource(R.string.desktop_guide_1f_tap) to stringResource(R.string.desktop_guide_trackpad_tap),
                        stringResource(R.string.desktop_guide_double_tap_drag) to stringResource(R.string.desktop_guide_trackpad_drag),
                        stringResource(R.string.desktop_guide_long_press) to stringResource(R.string.desktop_guide_right_click),
                    ),
                )
                HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
                GestureGuideSection(
                    title = stringResource(R.string.desktop_guide_direct_title),
                    rows = listOf(
                        stringResource(R.string.desktop_guide_1f_tap) to stringResource(R.string.desktop_guide_direct_tap),
                        stringResource(R.string.desktop_guide_1f_drag) to stringResource(R.string.desktop_guide_direct_drag),
                        stringResource(R.string.desktop_guide_long_press) to stringResource(R.string.desktop_guide_right_click),
                        stringResource(R.string.desktop_guide_2f_tap) to stringResource(R.string.desktop_guide_right_click),
                    ),
                )
                HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
                GestureGuideSection(
                    title = stringResource(R.string.desktop_guide_shared_title),
                    rows = listOf(
                        stringResource(R.string.desktop_guide_2f_tap) to stringResource(R.string.desktop_guide_right_click),
                        stringResource(R.string.desktop_guide_2f_slide) to stringResource(R.string.desktop_guide_scroll_pan),
                        stringResource(R.string.desktop_guide_pinch) to stringResource(R.string.desktop_guide_pinch_desc),
                        stringResource(R.string.desktop_guide_3f_tap) to stringResource(R.string.desktop_guide_middle_click),
                        stringResource(R.string.desktop_guide_4f_tap) to stringResource(R.string.desktop_guide_4f_tap_desc),
                        stringResource(R.string.desktop_guide_peripheral) to stringResource(R.string.desktop_guide_peripheral_desc),
                    ),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("desktop_gesture_guide_close")) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@Composable
private fun GestureGuideSection(
    title: String,
    rows: List<Pair<String, String>>,
) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = cs.onSurface, fontWeight = FontWeight.SemiBold)
        rows.forEach { (gesture, action) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = gesture,
                    modifier = Modifier.weight(0.42f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = cs.onSurface,
                )
                Text(
                    text = action,
                    modifier = Modifier.weight(0.58f),
                    fontSize = 11.sp,
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun externalInputCaptureLabelRes(state: ExternalInputUiState): Int = when {
    state.hasExternalKeyboard && state.hasExternalMouse -> R.string.desktop_ext_input_capture_both
    state.hasExternalKeyboard -> R.string.desktop_ext_input_capture_kb
    else -> R.string.desktop_ext_input_capture_mouse
}

internal fun externalInputScopeLabelRes(state: ExternalInputUiState): Int = when {
    state.grabbedKeyboard && state.grabbedMouse -> R.string.desktop_ext_input_scope_both
    state.grabbedKeyboard -> R.string.desktop_ext_input_scope_kb
    state.grabbedMouse -> R.string.desktop_ext_input_scope_mouse
    state.hasExternalKeyboard && state.hasExternalMouse -> R.string.desktop_ext_input_scope_both
    state.hasExternalKeyboard -> R.string.desktop_ext_input_scope_kb
    else -> R.string.desktop_ext_input_scope_mouse
}

@Composable
internal fun DesktopExternalInputBadge(
    state: ExternalInputUiState,
    onToggleCapture: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.hasExternalDevices) return
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val active = state.captureActive
    val paused = state.userGrabRequested && !active
    val label = when {
        active -> stringResource(R.string.desktop_ext_input_captured_fmt, stringResource(externalInputScopeLabelRes(state)))
        paused -> stringResource(R.string.desktop_ext_input_paused_fmt, stringResource(externalInputScopeLabelRes(state)))
        else -> stringResource(externalInputCaptureLabelRes(state))
    }
    OutlinedButton(
        onClick = onToggleCapture,
        modifier = modifier.testTag("desktop_ext_input_badge"),
        shape = RoundedCornerShape(AegisRadius.pill),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        border = BorderStroke(
            0.75.dp,
            when {
                active -> cs.primary
                paused -> semantic.statusPaused.copy(alpha = 0.70f)
                else -> semantic.terminalBorder
            },
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) cs.primary else semantic.terminalCanvas.copy(alpha = 0.86f),
            contentColor = if (active) cs.onPrimary else semantic.terminalInk,
        ),
    ) {
        when {
            active -> {
                StatusDot(color = cs.onPrimary, size = 5.dp)
                Spacer(Modifier.width(6.dp))
            }
            paused -> {
                StatusDot(color = semantic.statusPaused, size = 5.dp)
                Spacer(Modifier.width(6.dp))
            }
            else -> {
                Icon(
                    imageVector = if (state.hasExternalKeyboard) Icons.Rounded.Keyboard else Icons.Rounded.Mouse,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(5.dp))
            }
        }
        Text(
            text = label,
            modifier = Modifier.testTag("desktop_ext_input_badge_label"),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopTopStartBadges(
    externalMonitor: ExternalMonitorInfo?,
    externalMonitorActive: Boolean,
    onToggleExternalMonitor: () -> Unit,
    externalInput: ExternalInputUiState,
    showExternalInputBadge: Boolean,
    onToggleExternalInputCapture: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (externalMonitor == null && !(showExternalInputBadge && externalInput.hasExternalDevices)) return
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        externalMonitor?.let { mon ->
            OutlinedButton(
                onClick = onToggleExternalMonitor,
                modifier = Modifier.testTag("desktop_dp_badge"),
                shape = RoundedCornerShape(AegisRadius.pill),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                border = BorderStroke(0.75.dp, if (externalMonitorActive) cs.primary else semantic.terminalBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (externalMonitorActive) cs.primary else semantic.terminalCanvas.copy(alpha = 0.86f),
                    contentColor = if (externalMonitorActive) cs.onPrimary else semantic.terminalInk,
                ),
            ) {
                if (externalMonitorActive) StatusDot(color = cs.onPrimary, size = 5.dp)
                else Icon(Icons.Rounded.DesktopWindows, contentDescription = null, modifier = Modifier.size(14.dp))
                Text(
                    text = if (externalMonitorActive) " " + stringResource(R.string.workspace_dp_active) else " DP ${mon.width}×${mon.height}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showExternalInputBadge && externalInput.hasExternalDevices) {
            DesktopExternalInputBadge(
                state = externalInput,
                onToggleCapture = onToggleExternalInputCapture,
            )
        }
    }
}

@Composable
internal fun DesktopExternalInputHintPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank()) return
    val semantic = AegisTheme.semantic
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = semantic.terminalInk,
        textAlign = TextAlign.Center,
        maxLines = 2,
        modifier = modifier
            .widthIn(max = 360.dp)
            .background(semantic.terminalCanvas.copy(alpha = 0.92f), RoundedCornerShape(AegisRadius.card))
            .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.card))
            .padding(horizontal = 14.dp, vertical = 7.dp)
            .testTag("desktop_ext_input_hint_pill"),
    )
}
