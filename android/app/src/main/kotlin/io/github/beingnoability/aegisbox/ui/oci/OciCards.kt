package io.github.beingnoability.aegisbox.ui.oci

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@Composable
fun OciPodGroupCard(
    podId: String,
    podRecord: OciPodRecord?,
    livePod: LivePodStatus?,
    members: List<OciContainerConfig>,
    liveStatuses: Map<Int, LiveInstanceStatus>,
    daemonConnected: Boolean,
    busy: Boolean,
    onStartPod: () -> Unit,
    onStopPod: () -> Unit,
    onDeletePod: () -> Unit,
    onStartContainer: (OciContainerConfig) -> Unit,
    onRestartContainer: (OciContainerConfig) -> Unit,
    onStopContainer: (Int) -> Unit,
    onOpenContainerDetail: (Int) -> Unit,
    onEditContainer: (OciContainerConfig) -> Unit,
    onTrimContainer: (Int) -> Unit,
    onViewLogs: (Int) -> Unit,
    onShell: (Int) -> Unit,
    onDeleteContainer: (Int) -> Unit,
    onOpenPort: (OciPortConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    var expanded by remember(podId) { mutableStateOf(true) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val displayName = podRecord?.name?.takeIf { it.isNotBlank() }
        ?: livePod?.name?.takeIf { it.isNotBlank() }
        ?: podId.removePrefix("pod_")
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_pod_title),
            message = stringResource(R.string.confirm_delete_pod_body, displayName),
            confirmLabel = stringResource(R.string.oci_pod_delete),
            onConfirm = { showDeleteConfirm = false; onDeletePod() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_pod_$podId",
        )
    }

    Card(
        modifier = modifier.fillMaxWidth().testTag("pod_card_$podId"),
        shape = RoundedCornerShape(AegisRadius.card),
        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(AegisSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SingleLineTitle(text = displayName)
                        val hosts = livePod?.serviceHosts?.takeIf { it.isNotEmpty() }?.joinToString(", ")
                        val svcCountText = stringResource(
                            if (members.size == 1) R.string.oci_service_count_one else R.string.oci_service_count_other,
                            members.size,
                        )
                        Text(
                            text = svcCountText + if (hosts != null) " · $hosts" else "",
                            style = MaterialTheme.typography.bodySmall.tabular(),
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    StatusDot(
                        color = if (livePod != null) semantic.statusRunning else cs.onSurfaceVariant,
                        hollow = livePod == null,
                    )
                    IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (livePod != null) {
                        FilledTonalButton(
                            onClick = onStopPod,
                            enabled = !busy,
                            shape = btnShape,
                            colors = tonalColors,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text(stringResource(R.string.oci_pod_stop), fontSize = 12.sp) }
                    } else if (members.isNotEmpty()) {
                        Button(
                            onClick = onStartPod,
                            enabled = daemonConnected && !busy,
                            shape = btnShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text(stringResource(R.string.oci_pod_start), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                    }
                    OutlinedButton(
                        modifier = Modifier.testTag("pod_delete_$podId"),
                        onClick = { showDeleteConfirm = true },
                        enabled = !busy,
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text(stringResource(R.string.oci_pod_delete), color = cs.error, fontSize = 12.sp) }
                }
            }

            if (expanded && members.isNotEmpty()) {
                members.forEach { ct ->
                    SettingsHairlineDivider()
                    OciContainerContent(
                        ct = ct,
                        live = liveStatuses[ct.id],
                        daemonConnected = daemonConnected,
                        busy = busy,
                        onStart = { onStartContainer(ct) },
                        onRestart = { onRestartContainer(ct) },
                        onStop = { onStopContainer(ct.id) },
                        onShell = { onShell(ct.id) },
                        onLogs = { onViewLogs(ct.id) },
                        onDetails = { onOpenContainerDetail(ct.id) },
                        onEdit = { onEditContainer(ct) },
                        onTrim = { onTrimContainer(ct.id) },
                        onDelete = { onDeleteContainer(ct.id) },
                        onOpenPort = onOpenPort,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("oci_card_${ct.id}")
                            .clickable(onClick = { onOpenContainerDetail(ct.id) })
                            .padding(AegisSpacing.lg),
                    )
                }
            }
        }
    }
}

@Composable
fun OciContainerCard(
    ct: OciContainerConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    onStart: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onShell: () -> Unit,
    onLogs: () -> Unit,
    onDetails: () -> Unit,
    onEdit: () -> Unit,
    onTrim: () -> Unit,
    onDelete: () -> Unit,
    onOpenPort: (OciPortConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    AegisCard(
        modifier = modifier.testTag("oci_card_${ct.id}"),
        onClick = onDetails,
    ) {
        OciContainerContent(
            ct = ct,
            live = live,
            daemonConnected = daemonConnected,
            busy = busy,
            onStart = onStart,
            onRestart = onRestart,
            onStop = onStop,
            onShell = onShell,
            onLogs = onLogs,
            onDetails = onDetails,
            onEdit = onEdit,
            onTrim = onTrim,
            onDelete = onDelete,
            onOpenPort = onOpenPort,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun OciContainerContent(
    ct: OciContainerConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    onStart: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onShell: () -> Unit,
    onLogs: () -> Unit,
    onDetails: () -> Unit,
    onEdit: () -> Unit,
    onTrim: () -> Unit,
    onDelete: () -> Unit,
    onOpenPort: (OciPortConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val haptics = LocalHapticFeedback.current
    val running = live != null && live.state == "Running"
    val crashLoop = live?.ociCrashLoop == true
    val backingOff = !running && !crashLoop && live != null && ct.restartPolicy != "no" && live.ociRestartCount > 0
    var menuExpanded by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_ct_title),
            message = stringResource(R.string.confirm_delete_ct_body, ct.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_ct_${ct.id}",
        )
    }

    val dotColor = when {
        crashLoop -> semantic.statusDanger
        running -> semantic.statusRunning
        else -> cs.onSurfaceVariant
    }
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(
                    text = ct.name,
                    modifier = Modifier.testTag("oci_card_title_${ct.id}"),
                    fontSize = 15.sp,
                )
                val healthLabel = when (live?.ociHealthStatus) {
                    "healthy" -> " · ${stringResource(R.string.oci_health_healthy)}"
                    "unhealthy" -> " · ${stringResource(R.string.oci_health_unhealthy)}"
                    "starting" -> " · ${stringResource(R.string.oci_health_starting)}"
                    else -> ""
                }
                val exitLabel = if (!running && !crashLoop && live?.ociExitCode != null) {
                    " · ${stringResource(R.string.oci_status_exit_code, live.ociExitCode)}"
                } else ""
                Text(
                    text = ct.imageRef + healthLabel + exitLabel,
                    color = if (crashLoop) cs.error else cs.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (crashLoop) {
                StatusPill(stringResource(R.string.oci_status_crash_loop), semantic.statusDanger)
            } else {
                StatusDot(color = dotColor, hollow = !running, size = 7.dp)
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(34.dp).testTag("oci_card_more_${ct.id}"),
                ) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = cs.onSurfaceVariant)
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = cs.surfaceContainerHigh,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.oci_ct_details), color = cs.onSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Info, null, tint = cs.onSurfaceVariant) },
                        onClick = { menuExpanded = false; onDetails() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.oci_ct_configure), color = cs.onSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Tune, null, tint = cs.onSurfaceVariant) },
                        enabled = !busy,
                        onClick = { menuExpanded = false; onEdit() },
                    )
                    if (running) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.oci_ct_trim), color = cs.onSurface) },
                            leadingIcon = { Icon(Icons.Rounded.Settings, null, tint = cs.onSurfaceVariant) },
                            enabled = !busy,
                            onClick = { menuExpanded = false; onTrim() },
                        )
                    }
                    DropdownMenuItem(
                        modifier = Modifier.testTag("oci_card_delete_${ct.id}"),
                        text = { Text(stringResource(R.string.action_delete), color = cs.error) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = cs.error) },
                        enabled = !busy && !running,
                        onClick = { menuExpanded = false; showDeleteConfirm = true },
                    )
                }
            }
        }

        if (ct.ports.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ct.ports.forEach { port ->
                    val hostAddr = if (port.bindLan) "0.0.0.0" else "127.0.0.1"
                    val isTcp = port.protocol.equals("tcp", ignoreCase = true)
                    val label = "$hostAddr:${port.hostPort}→${port.containerPort}" + if (!isTcp) "/udp" else ""
                    StatusPill(
                        text = label,
                        color = if (port.bindLan) semantic.statusPaused else cs.onSurfaceVariant,
                        showDot = port.bindLan,
                        onClick = if (running && isTcp) { { onOpenPort(port) } } else null,
                        modifier = Modifier.testTag("oci_port_${ct.id}_${port.hostPort}"),
                    )
                }
            }
        }

        if (live != null && live.state == "Running") {
            val memMb = live.memoryBytes / (1024 * 1024)
            val lim = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else stringResource(R.string.oci_mem_auto)
            val tasksText = stringResource(
                if (live.taskCount == 1) R.string.host_tasks_one else R.string.host_tasks_other,
                live.taskCount,
            )
            Text(
                text = "${stringResource(R.string.metric_ram)} $memMb / $lim · $tasksText",
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!running) {
                Button(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStart()
                    },
                    enabled = daemonConnected && !busy,
                    shape = btnShape,
                    modifier = Modifier.testTag("oci_card_start_${ct.id}"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
                if (backingOff) {
                    FilledTonalButton(
                        onClick = onStop,
                        shape = btnShape,
                        colors = tonalColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) { Text(stringResource(R.string.oci_ct_cancel_restart), fontSize = 12.sp) }
                }
            } else {
                FilledTonalButton(
                    onClick = onShell,
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("oci_card_shell_${ct.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.oci_ct_shell), fontWeight = FontWeight.Medium, fontSize = 12.sp)
                }
                FilledTonalButton(
                    onClick = onRestart,
                    enabled = daemonConnected && !busy,
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("oci_card_restart_${ct.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.oci_ct_restart), fontSize = 12.sp)
                }
                FilledTonalButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStop()
                    },
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("oci_card_stop_${ct.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.linux_action_stop), fontSize = 12.sp)
                }
            }
            FilledTonalButton(
                onClick = onLogs,
                shape = btnShape,
                colors = tonalColors,
                modifier = Modifier.testTag("oci_card_logs_${ct.id}"),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Rounded.Description, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.oci_ct_logs), fontSize = 12.sp)
            }
        }
    }
}
