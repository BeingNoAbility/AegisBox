package com.aegisbox.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.theme.AegisColors

@Composable
fun AegisCard(
    modifier: Modifier = Modifier,
    containerColor: Color = AegisColors.Surface,
    borderColor: Color = AegisColors.Border.copy(alpha = 0.65f),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val cardMod = if (onClick != null) modifier.clip(shape).clickable(onClick = onClick) else modifier
    Card(
        modifier = cardMod.fillMaxWidth(),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(999.dp)
    val base = modifier
        .clip(shape)
        .background(color.copy(alpha = 0.16f), shape)
        .border(1.dp, color.copy(alpha = 0.55f), shape)
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }
        .padding(horizontal = 10.dp, vertical = 4.dp)
    Box(modifier = base, contentAlignment = Alignment.Center) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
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
    accentColor: Color = AegisColors.Cyan,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(AegisColors.SurfaceVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = AegisColors.Muted,
            fontSize = 11.sp,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            color = accentColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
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
            Text(
                text = title,
                color = AegisColors.OnSurface,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                Text(
                    text = "($count)",
                    color = AegisColors.Muted,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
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
    color: Color = AegisColors.OnSurface,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = FontWeight.Bold,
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
    AegisCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = AegisColors.Cyan,
                modifier = Modifier.size(36.dp),
            )
            Text(
                text = title,
                color = AegisColors.OnSurface,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
            )
            Text(
                text = body,
                color = AegisColors.Muted,
                fontSize = 13.sp,
            )
            if (ctaLabel != null && onCtaClick != null) {
                Spacer(Modifier.height(2.dp))
                Button(
                    onClick = onCtaClick,
                    enabled = ctaEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AegisColors.Emerald,
                        contentColor = AegisColors.Bg,
                    ),
                ) {
                    Text(ctaLabel, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    accentColor: Color = AegisColors.Red,
    testTagPrefix: String = "danger_confirm",
) {
    AlertDialog(
        modifier = Modifier.testTag("${testTagPrefix}_dialog"),
        onDismissRequest = onDismiss,
        containerColor = AegisColors.Surface,
        title = {
            Text(
                text = title,
                color = accentColor,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
            )
        },
        text = {
            Text(
                text = message,
                color = AegisColors.OnSurface,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("${testTagPrefix}_confirm"),
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    contentColor = AegisColors.Bg,
                ),
            ) {
                Text(confirmLabel, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.testTag("${testTagPrefix}_cancel"),
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.action_cancel), color = AegisColors.Muted)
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
    val runningLinux = state.liveStatuses.values.count { !it.isOci && it.state != "Stopped" }
    val runningOci = state.liveStatuses.values.count { it.isOci && it.state == "Running" }
    val proxyLabel = when (state.vpnProxyMode) {
        "on" -> stringResource(R.string.settings_vpn_on)
        "off" -> stringResource(R.string.settings_vpn_off)
        else -> stringResource(R.string.settings_vpn_auto)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = AegisColors.Surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleLineTitle(
                    text = stringResource(R.string.host_overview_title),
                    modifier = Modifier.weight(1f),
                )
                StatusPill(
                    text = if (state.daemonConnected) stringResource(R.string.status_online)
                    else stringResource(R.string.status_offline),
                    color = if (state.daemonConnected) AegisColors.Emerald else AegisColors.Amber,
                )
            }
            HorizontalDivider(color = AegisColors.Border)
            OverviewRow(stringResource(R.string.host_overview_running_linux), runningLinux.toString())
            OverviewRow(stringResource(R.string.host_overview_running_oci), runningOci.toString())
            OverviewRow(
                stringResource(R.string.host_overview_dns_port),
                if (state.dnsPort > 0) "127.0.53.1 (:${state.dnsPort})" else "—",
            )
            OverviewRow(
                stringResource(R.string.host_overview_network_mode),
                if (state.vpnProxyPort > 0 && state.vpnProxyMode != "off") "$proxyLabel (:${state.vpnProxyPort})"
                else proxyLabel,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        onRefresh()
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.action_refresh), color = AegisColors.Cyan)
                }
                Button(
                    onClick = {
                        onDismiss()
                        onOpenDiagnostics()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AegisColors.Emerald,
                        contentColor = AegisColors.Bg,
                    ),
                ) {
                    Text(
                        stringResource(R.string.host_overview_open_diag),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun OverviewRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = AegisColors.Muted, fontSize = 13.sp)
        Text(
            value,
            color = AegisColors.OnSurface,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}
