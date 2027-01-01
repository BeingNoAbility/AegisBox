package io.github.beingnoability.aegisbox.ui.workspace

import android.view.PointerIcon
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.ui.DesktopBootPhase
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.ExternalInputUiState
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlin.math.abs
import kotlin.math.hypot

@Composable
internal fun BoxScope.DesktopPreWarmOverlay(
    visible: Boolean,
    desktop: DesktopUiState,
    onRetry: () -> Unit,
    onCancelInstall: () -> Unit = {},
    onFallbackOpenbox: () -> Unit = {},
    onOpenRawX11: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val phase = desktop.desktopBootPhase
    var showLogs by remember(phase) { mutableStateOf(false) }

    val targetProgress = when {
        phase == DesktopBootPhase.INSTALLING_DESKTOP && desktop.desktopInstallProgress > 0f ->
            (0.35f + desktop.desktopInstallProgress.coerceIn(0f, 1f) * 0.50f)
        else -> phase.progress.coerceIn(0f, 1f)
    }
    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow),
        label = "desktop_boot_progress",
    )

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(220)),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(semantic.terminalCanvas),
            contentAlignment = Alignment.Center,
        ) {
        val headline = when (phase) {
            DesktopBootPhase.CONNECTING_DISPLAY -> stringResource(R.string.desktop_boot_connecting_display)
            DesktopBootPhase.CHECKING_ENV -> stringResource(R.string.desktop_boot_checking_env)
            DesktopBootPhase.INSTALLING_DESKTOP -> UiMessageMapper.desktopInstallStageLabel(
                desktop.desktopInstallStage,
                desktop.desktopInstallPkgCount,
            ).asString()
            DesktopBootPhase.STARTING_DESKTOP -> stringResource(R.string.desktop_boot_starting)
            DesktopBootPhase.FAILED -> stringResource(R.string.desktop_boot_failed)
            else -> ""
        }
        Card(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(min = 264.dp, max = 344.dp)
                .testTag("desktop_prewarm_card"),
            shape = RoundedCornerShape(AegisRadius.card),
            colors = CardDefaults.cardColors(containerColor = semantic.terminalCanvas),
            border = BorderStroke(0.75.dp, semantic.terminalBorder),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = semantic.terminalInk,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).testTag("desktop_boot_headline"),
                    )
                    if (phase != DesktopBootPhase.FAILED) {
                        Text(
                            text = "${(targetProgress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = semantic.terminalInk.copy(alpha = 0.65f),
                        )
                    }
                }

                if (phase == DesktopBootPhase.INSTALLING_DESKTOP) {
                    val isFullDe = DesktopProfiles.normalizeId(desktop.activeDesktopProfile) != DesktopProfiles.ID_OPENBOX
                    Text(
                        text = UiMessageMapper.desktopProfileName(desktop.activeDesktopProfile).asString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.primaryFixedDim,
                    )
                    if (desktop.desktopInstallDetail.isNotBlank()) {
                        Text(
                            text = desktop.desktopInstallDetail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = semantic.terminalInk.copy(alpha = 0.68f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = stringResource(
                                if (isFullDe) R.string.de_boot_installing_full_hint else R.string.desktop_boot_installing_hint,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.terminalInk.copy(alpha = 0.68f),
                        )
                    }
                }

                val activeLogs = desktop.desktopInstanceId?.let { desktop.desktopInstallLogsByInstance[it] }
                    ?.takeIf { it.isNotEmpty() } ?: desktop.desktopInstallLogs

                if (phase != DesktopBootPhase.FAILED) {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(AegisRadius.pill)),
                        color = cs.primaryFixedDim,
                        trackColor = semantic.terminalInk.copy(alpha = 0.14f),
                        drawStopIndicator = {},
                        gapSize = 0.dp,
                    )
                    if (phase == DesktopBootPhase.INSTALLING_DESKTOP) {
                        if (showLogs && activeLogs.isNotEmpty()) {
                            val installLogScroll = rememberScrollState()
                            LaunchedEffect(activeLogs.lastOrNull(), installLogScroll.maxValue) {
                                installLogScroll.scrollTo(installLogScroll.maxValue)
                            }
                            Text(
                                text = activeLogs.takeLast(12).joinToString("\n"),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = semantic.terminalInk.copy(alpha = 0.85f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 120.dp)
                                    .clip(RoundedCornerShape(AegisRadius.control))
                                    .background(semantic.terminalCanvas)
                                    .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.control))
                                    .verticalScroll(installLogScroll)
                                    .padding(8.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (activeLogs.isNotEmpty()) {
                                TextButton(
                                    onClick = { showLogs = !showLogs },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        stringResource(if (showLogs) R.string.de_details_hide else R.string.de_details_show),
                                        color = semantic.terminalInk.copy(alpha = 0.78f),
                                    )
                                }
                            } else {
                                Box(Modifier.height(1.dp))
                            }
                            if (desktop.desktopInstallCancellable) {
                                OutlinedButton(
                                    onClick = onCancelInstall,
                                    modifier = Modifier.testTag("desktop_boot_cancel_btn"),
                                    shape = RoundedCornerShape(AegisRadius.control),
                                    border = BorderStroke(0.75.dp, semantic.terminalBorder),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Text(stringResource(R.string.action_cancel), color = semantic.terminalInk, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                } else {
                    val errDetail = desktop.desktopBootError?.asString().orEmpty()
                    if (errDetail.isNotBlank()) {
                        Text(
                            text = errDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.terminalInk.copy(alpha = 0.72f),
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (activeLogs.isNotEmpty()) {
                        TextButton(
                            modifier = Modifier.testTag("desktop_boot_error_logs_toggle"),
                            onClick = { showLogs = !showLogs },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            Text(
                                stringResource(if (showLogs) R.string.de_details_hide else R.string.de_details_show),
                                color = semantic.terminalInk.copy(alpha = 0.78f),
                            )
                        }
                        if (showLogs) {
                            val failLogScroll = rememberScrollState()
                            LaunchedEffect(activeLogs.lastOrNull(), failLogScroll.maxValue) {
                                failLogScroll.scrollTo(failLogScroll.maxValue)
                            }
                            Text(
                                text = activeLogs.takeLast(12).joinToString("\n"),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = semantic.terminalInk.copy(alpha = 0.85f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 120.dp)
                                    .clip(RoundedCornerShape(AegisRadius.control))
                                    .background(semantic.terminalCanvas)
                                    .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.control))
                                    .verticalScroll(failLogScroll)
                                    .padding(8.dp),
                            )
                        }
                    }
                    if (desktop.desktopConnected) {
                        OutlinedButton(
                            onClick = onOpenRawX11,
                            modifier = Modifier.fillMaxWidth().testTag("desktop_boot_raw_x11_btn"),
                            shape = RoundedCornerShape(AegisRadius.control),
                            border = BorderStroke(0.75.dp, semantic.terminalBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                stringResource(R.string.desktop_open_raw_x11),
                                color = semantic.terminalInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (DesktopProfiles.normalizeId(desktop.activeDesktopProfile) != DesktopProfiles.ID_OPENBOX) {
                            OutlinedButton(
                                onClick = onFallbackOpenbox,
                                modifier = Modifier.weight(1f, fill = false).testTag("desktop_boot_fallback_openbox_btn"),
                                shape = RoundedCornerShape(AegisRadius.control),
                                border = BorderStroke(0.75.dp, semantic.terminalBorder),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    stringResource(R.string.de_fallback_openbox),
                                    color = semantic.terminalInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(
                            onClick = onRetry,
                            modifier = Modifier.testTag("desktop_boot_retry_btn"),
                            shape = RoundedCornerShape(AegisRadius.control),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.action_retry), fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
internal fun ExternalMonitorTrackpadSurface(
    pointerX: Int,
    pointerY: Int,
    onRelativeMove: (Float, Float) -> Unit,
    onClick: (Int) -> Unit,
    externalInput: ExternalInputUiState = ExternalInputUiState(),
    onToggleExternalInputCapture: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val hostView = LocalView.current
    DisposableEffect(hostView, externalInput.grabbedMouse) {
        val prevIcon = hostView.pointerIcon
        if (externalInput.grabbedMouse) {
            runCatching {
                hostView.pointerIcon = PointerIcon.getSystemIcon(hostView.context, PointerIcon.TYPE_NULL)
            }
        }
        onDispose {
            if (externalInput.grabbedMouse) {
                runCatching { hostView.pointerIcon = prevIcon }
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(semantic.terminalCanvas)
            .padding(16.dp)
            .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.card)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        var maxPointers = 0
                        var downTimeMs = 0L
                        var totalDist = 0f
                        var scrollAccumY = 0f
                        var prevAvgX = 0f
                        var prevAvgY = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            val count = pressed.size
                            when (event.type) {
                                PointerEventType.Press -> {
                                    if (maxPointers == 0) {
                                        downTimeMs = System.currentTimeMillis()
                                        totalDist = 0f
                                        scrollAccumY = 0f
                                    }
                                    if (count > maxPointers) maxPointers = count
                                    if (count > 0) {
                                        prevAvgX = pressed.map { it.position.x }.average().toFloat()
                                        prevAvgY = pressed.map { it.position.y }.average().toFloat()
                                    }
                                }
                                PointerEventType.Move -> {
                                    if (count > 0) {
                                        val avgX = pressed.map { it.position.x }.average().toFloat()
                                        val avgY = pressed.map { it.position.y }.average().toFloat()
                                        val dx = avgX - prevAvgX
                                        val dy = avgY - prevAvgY
                                        prevAvgX = avgX
                                        prevAvgY = avgY
                                        totalDist += hypot(dx, dy)
                                        if (count >= 2) {
                                            scrollAccumY += dy
                                            while (abs(scrollAccumY) >= 28f) {
                                                if (scrollAccumY > 0f) {
                                                    onClick(5); scrollAccumY -= 28f
                                                } else {
                                                    onClick(4); scrollAccumY += 28f
                                                }
                                            }
                                        } else if (maxPointers == 1) {
                                            onRelativeMove(dx, dy)
                                        }
                                        pressed.forEach { it.consume() }
                                    }
                                }
                                PointerEventType.Release -> {
                                    if (count == 0) {
                                        val elapsed = System.currentTimeMillis() - downTimeMs
                                        if (elapsed < 260L && totalDist < 24f) {
                                            if (maxPointers >= 2) onClick(3) else onClick(1)
                                        }
                                        maxPointers = 0
                                    }
                                }
                            }
                        }
                    }
                },
        )
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.workspace_external_active_title),
                style = MaterialTheme.typography.titleSmall,
                color = semantic.terminalInk,
            )
            Text(
                text = stringResource(R.string.workspace_trackpad_hint),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.terminalInk.copy(alpha = 0.65f),
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Text(
                text = stringResource(R.string.workspace_cursor_pos, pointerX, pointerY),
                style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
                color = semantic.terminalInk.copy(alpha = 0.55f),
            )
            if (externalInput.hasExternalDevices) {
                val captured = externalInput.captureActive
                val paused = externalInput.userGrabRequested && !captured
                OutlinedButton(
                    onClick = onToggleExternalInputCapture,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .heightIn(min = 44.dp)
                        .testTag("external_monitor_ext_input_btn"),
                    shape = RoundedCornerShape(AegisRadius.pill),
                    border = BorderStroke(
                        0.75.dp,
                        when {
                            captured -> cs.primary
                            paused -> semantic.statusPaused.copy(alpha = 0.70f)
                            else -> semantic.terminalBorder
                        },
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (captured) cs.primary else semantic.terminalCanvas.copy(alpha = 0.90f),
                        contentColor = if (captured) cs.onPrimary else semantic.terminalInk,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    when {
                        captured -> StatusDot(color = cs.onPrimary, size = 6.dp)
                        paused -> StatusDot(color = semantic.statusPaused, size = 6.dp)
                        else -> Icon(
                            imageVector = if (externalInput.hasExternalKeyboard) Icons.Rounded.Keyboard else Icons.Rounded.Mouse,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when {
                            captured -> stringResource(R.string.desktop_ext_input_release_action)
                            paused -> stringResource(R.string.desktop_ext_input_paused_fmt, stringResource(externalInputScopeLabelRes(externalInput)))
                            else -> stringResource(externalInputCaptureLabelRes(externalInput))
                        },
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
