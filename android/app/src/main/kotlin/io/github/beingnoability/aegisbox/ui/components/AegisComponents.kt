package io.github.beingnoability.aegisbox.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@Composable
fun StatusDot(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 7.dp,
    hollow: Boolean = false,
) {
    val animatedColor by animateColorAsState(
        targetValue = color,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "status_dot_color",
    )
    val dotMod = if (hollow) {
        modifier.size(size).border(1.5.dp, animatedColor, CircleShape)
    } else {
        modifier.size(size).background(animatedColor, CircleShape)
    }
    Box(modifier = dotMod)
}

@Composable
fun AegisCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(AegisRadius.card)
    val cardMod = if (onClick != null) modifier.clip(shape).clickable(onClick = onClick) else modifier
    Card(
        modifier = cardMod.fillMaxWidth(),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = borderColor?.let { BorderStroke(1.dp, it) },
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier.padding(AegisSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
fun GroupedSettingsCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, bottom = AegisSpacing.sm),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AegisRadius.card),
            colors = CardDefaults.cardColors(containerColor = containerColor),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
fun SettingsHairlineDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(horizontal = AegisSpacing.lg),
        thickness = 0.75.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    showDot: Boolean = true,
) {
    val shape = RoundedCornerShape(AegisRadius.pill)
    val base = modifier
        .clip(shape)
        .background(MaterialTheme.colorScheme.surfaceContainer, shape)
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }
        .padding(horizontal = 10.dp, vertical = 5.dp)
    Row(
        modifier = base,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showDot) StatusDot(color = color, size = 6.dp)
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MetricChip(
    label: String,
    value: String,
    accentColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = accentColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SectionHeader(
    title: String,
    count: Int? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count != null) {
                Text("($count)", style = MaterialTheme.typography.labelMedium.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun SingleLineTitle(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 16.sp,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun EmptyStateCard(
    icon: ImageVector,
    title: String,
    body: String,
    ctaLabel: String? = null,
    onCtaClick: (() -> Unit)? = null,
    ctaEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    AegisCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = AegisSpacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier.size(52.dp).background(cs.surfaceContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(26.dp))
            }
            Text(title, style = MaterialTheme.typography.titleMedium, color = cs.onSurface, textAlign = TextAlign.Center)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
            if (ctaLabel != null && onCtaClick != null) {
                Spacer(Modifier.height(AegisSpacing.xs))
                Button(onClick = onCtaClick, enabled = ctaEnabled, shape = RoundedCornerShape(AegisRadius.control)) {
                    Text(ctaLabel, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
fun DangerConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    accentColor: Color = MaterialTheme.colorScheme.error,
    testTagPrefix: String = "danger_confirm",
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val confirmContentColor = when {
        accentColor == cs.error -> cs.onError
        accentColor == cs.primary -> cs.onPrimary
        accentColor.luminance() > 0.45f -> semantic.terminalCanvas
        else -> semantic.terminalInk
    }

    AlertDialog(
        modifier = Modifier.testTag("${testTagPrefix}_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = { Text(title, style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("${testTagPrefix}_confirm"),
                onClick = onConfirm,
                shape = RoundedCornerShape(AegisRadius.control),
                colors = ButtonDefaults.buttonColors(containerColor = accentColor, contentColor = confirmContentColor),
            ) {
                Text(confirmLabel, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(modifier = Modifier.testTag("${testTagPrefix}_cancel"), onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostOverviewSheet(
    state: AegisUiState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    var showRefreshedNotice by remember { mutableStateOf(false) }
    val runningLinux = state.liveStatuses.values.count { !it.isOci && it.state != "Stopped" }
    val runningOci = state.liveStatuses.values.count { it.isOci && it.state == "Running" }
    val proxyLabel = when (state.vpnProxyMode) {
        "on" -> stringResource(R.string.settings_vpn_on)
        "off" -> stringResource(R.string.settings_vpn_off)
        else -> stringResource(R.string.settings_vpn_auto)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleLineTitle(stringResource(R.string.host_overview_title), modifier = Modifier.weight(1f))
                StatusPill(
                    text = if (state.daemonConnected) stringResource(R.string.status_online) else stringResource(R.string.status_offline),
                    color = if (state.daemonConnected) semantic.statusRunning else semantic.statusPaused,
                )
            }
            HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
            OverviewRow(stringResource(R.string.host_overview_running_linux), runningLinux.toString())
            OverviewRow(stringResource(R.string.host_overview_running_oci), runningOci.toString())
            OverviewRow(stringResource(R.string.host_overview_dns_port), if (state.dnsPort > 0) "127.0.53.1 (:${state.dnsPort})" else "—")
            OverviewRow(
                stringResource(R.string.host_overview_network_mode),
                if (state.vpnProxyPort > 0 && state.vpnProxyMode != "off") "$proxyLabel (:${state.vpnProxyPort})" else proxyLabel,
            )
            if (showRefreshedNotice) {
                Row(
                    modifier = Modifier.testTag("host_overview_refreshed_notice"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(color = semantic.statusRunning, size = 6.dp)
                    Text(
                        text = stringResource(R.string.host_overview_refreshed),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.statusRunning,
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(0.88f).testTag("host_overview_refresh_btn"),
                    onClick = {
                        onRefresh()
                        showRefreshedNotice = true
                    },
                    shape = RoundedCornerShape(AegisRadius.control),
                    border = BorderStroke(1.dp, cs.outline),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Text(stringResource(R.string.action_refresh), color = cs.onSurface, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    modifier = Modifier.weight(1.12f).testTag("host_overview_diag_btn"),
                    onClick = { onDismiss(); onOpenDiagnostics() },
                    shape = RoundedCornerShape(AegisRadius.control),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.host_overview_open_diag_short),
                        modifier = Modifier.testTag("host_overview_diag_label"),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(AegisSpacing.lg))
        }
    }
}

@Composable
private fun OverviewRow(label: String, value: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium.tabular(), color = cs.onSurface, fontWeight = FontWeight.Medium)
    }
}
