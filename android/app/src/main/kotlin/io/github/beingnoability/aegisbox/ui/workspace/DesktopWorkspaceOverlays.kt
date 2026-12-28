package io.github.beingnoability.aegisbox.ui.workspace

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.DesktopBootPhase
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.asString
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
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val phase = desktop.desktopBootPhase
    val animatedProgress by animateFloatAsState(
        targetValue = phase.progress.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow),
        label = "desktop_boot_progress",
    )

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(220)),
        modifier = Modifier.align(Alignment.Center),
    ) {
        val headline = when (phase) {
            DesktopBootPhase.CONNECTING_DISPLAY -> stringResource(R.string.desktop_boot_connecting_display)
            DesktopBootPhase.CHECKING_ENV -> stringResource(R.string.desktop_boot_checking_env)
            DesktopBootPhase.INSTALLING_DESKTOP -> stringResource(R.string.desktop_boot_installing)
            DesktopBootPhase.STARTING_DESKTOP -> stringResource(R.string.desktop_boot_starting)
            DesktopBootPhase.FAILED -> stringResource(R.string.desktop_boot_failed)
            else -> ""
        }
        Card(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(min = 248.dp, max = 320.dp)
                .testTag("desktop_prewarm_card"),
            shape = RoundedCornerShape(AegisRadius.card),
            colors = CardDefaults.cardColors(containerColor = semantic.terminalCanvas.copy(alpha = 0.92f)),
            border = BorderStroke(0.75.dp, semantic.terminalBorder),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = semantic.terminalInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (phase != DesktopBootPhase.FAILED) {
                        Text(
                            text = "${(phase.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = semantic.terminalInk.copy(alpha = 0.65f),
                        )
                    }
                }

                if (phase == DesktopBootPhase.INSTALLING_DESKTOP) {
                    Text(
                        text = stringResource(R.string.desktop_boot_installing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.terminalInk.copy(alpha = 0.68f),
                    )
                }

                if (phase != DesktopBootPhase.FAILED) {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(AegisRadius.pill)),
                        color = cs.primary,
                        trackColor = semantic.terminalInk.copy(alpha = 0.14f),
                        drawStopIndicator = {},
                        gapSize = 0.dp,
                    )
                } else {
                    val errDetail = desktop.desktopBootError?.asString().orEmpty()
                    if (errDetail.isNotBlank()) {
                        Text(
                            text = errDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.terminalInk.copy(alpha = 0.72f),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button(
                            onClick = onRetry,
                            modifier = Modifier.testTag("desktop_boot_retry_btn"),
                            shape = RoundedCornerShape(AegisRadius.control),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.action_retry), fontWeight = FontWeight.Medium)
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
) {
    val semantic = AegisTheme.semantic
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(semantic.terminalCanvas)
            .padding(16.dp)
            .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.card))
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
        contentAlignment = Alignment.Center,
    ) {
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
        }
    }
}
