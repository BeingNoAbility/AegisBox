package com.aegisbox.app.ui.oci

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.LivePodStatus
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPodRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.MetricChip
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors
import java.util.Locale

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
    var expanded by remember(podId) { mutableStateOf(true) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val displayName = podRecord?.name ?: livePod?.name ?: podId

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_pod_title),
            message = stringResource(R.string.confirm_delete_pod_body, displayName),
            confirmLabel = stringResource(R.string.oci_pod_delete),
            onConfirm = {
                showDeleteConfirm = false
                onDeletePod()
            },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_pod_$podId",
        )
    }

    AegisCard(
        modifier = modifier.testTag("pod_card_$podId"),
        borderColor = AegisColors.Cyan.copy(alpha = 0.45f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = displayName, color = AegisColors.Cyan)
                Text(
                    text = "${members.size} service(s)" +
                        if (livePod != null && livePod.serviceHosts.isNotEmpty())
                            " · ${livePod.serviceHosts.joinToString(", ")}"
                        else "",
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusPill(
                text = if (livePod != null) stringResource(R.string.oci_pod_online)
                else stringResource(R.string.status_stopped),
                color = if (livePod != null) AegisColors.Emerald else AegisColors.Muted,
            )
            IconButton(onClick = { expanded = !expanded }) {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = AegisColors.Muted,
                )
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (livePod != null) {
                OutlinedButton(
                    onClick = onStopPod,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.oci_pod_stop), color = AegisColors.Amber, fontSize = 12.sp) }
            } else if (members.isNotEmpty()) {
                OutlinedButton(
                    onClick = onStartPod,
                    enabled = daemonConnected && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.oci_pod_start), color = AegisColors.Emerald, fontSize = 12.sp) }
            }
            OutlinedButton(
                modifier = Modifier.testTag("pod_delete_$podId"),
                onClick = { showDeleteConfirm = true },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text(stringResource(R.string.oci_pod_delete), color = AegisColors.Red, fontSize = 12.sp) }
        }

        if (expanded && members.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                members.forEach { ct ->
                    OciContainerCard(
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
                        containerColor = AegisColors.SurfaceVariant,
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
    containerColor: Color = AegisColors.Surface,
) {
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
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_ct_${ct.id}",
        )
    }

    AegisCard(
        modifier = modifier.testTag("oci_card_${ct.id}"),
        containerColor = containerColor,
        onClick = onDetails,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SingleLineTitle(
                text = ct.name,
                modifier = Modifier
                    .weight(1f)
                    .testTag("oci_card_title_${ct.id}"),
                fontSize = 15.sp,
            )
            StatusPill(
                text = when {
                    crashLoop -> "Crash-Loop"
                    running -> stringResource(R.string.status_running)
                    live?.ociExitCode != null -> "Exit ${live.ociExitCode}"
                    else -> stringResource(R.string.status_stopped)
                },
                color = when {
                    crashLoop -> AegisColors.Red
                    running -> AegisColors.Emerald
                    else -> AegisColors.Muted
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = ct.imageRef,
                modifier = Modifier.weight(1f),
                color = AegisColors.Muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            live?.ociHealthStatus?.let { hst ->
                val hcColor = when (hst) {
                    "healthy" -> AegisColors.Emerald
                    "unhealthy" -> AegisColors.Red
                    else -> AegisColors.Amber
                }
                StatusPill(text = hst.uppercase(), color = hcColor)
            }
        }

        if (ct.ports.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ct.ports.forEach { port ->
                    val hostAddr = if (port.bindLan) "0.0.0.0" else "127.0.0.1"
                    val isTcp = port.protocol.equals("tcp", ignoreCase = true)
                    val label = "$hostAddr:${port.hostPort}→${port.containerPort}" + if (!isTcp) "/udp" else ""
                    StatusPill(
                        text = label,
                        color = if (port.bindLan) AegisColors.Amber else AegisColors.Cyan,
                        onClick = if (isTcp) { { onOpenPort(port) } } else null,
                        modifier = Modifier.testTag("oci_port_${ct.id}_${port.hostPort}"),
                    )
                }
            }
        }

        if (live != null && live.state == "Running") {
            val memMb = live.memoryBytes / (1024 * 1024)
            val lim = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else "Auto"
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricChip("RAM", "$memMb / $lim", AegisColors.Cyan)
                MetricChip("Tasks", live.taskCount.toString(), AegisColors.Emerald)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!running) {
                    Button(
                        onClick = onStart,
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.testTag("oci_card_start_${ct.id}"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(15.dp))
                        Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    if (backingOff) {
                        OutlinedButton(onClick = onStop, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)) {
                            Text(stringResource(R.string.oci_ct_cancel_restart), color = AegisColors.Amber, fontSize = 12.sp)
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.testTag("oci_card_stop_${ct.id}"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, null, tint = AegisColors.Red, modifier = Modifier.size(15.dp))
                        Text(" " + stringResource(R.string.linux_action_stop), color = AegisColors.Red, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onRestart,
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.testTag("oci_card_restart_${ct.id}"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Icon(Icons.Rounded.Refresh, null, tint = AegisColors.Amber, modifier = Modifier.size(15.dp))
                        Text(" " + stringResource(R.string.oci_ct_restart), color = AegisColors.Amber, fontSize = 12.sp)
                    }
                    Button(
                        onClick = onShell,
                        modifier = Modifier.testTag("oci_card_shell_${ct.id}"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                    ) {
                        Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(14.dp))
                        Text(" " + stringResource(R.string.oci_ct_shell), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
                OutlinedButton(
                    onClick = onLogs,
                    modifier = Modifier.testTag("oci_card_logs_${ct.id}"),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(Icons.Rounded.Description, null, tint = AegisColors.Muted, modifier = Modifier.size(14.dp))
                    Text(" " + stringResource(R.string.oci_ct_logs), fontSize = 12.sp)
                }
            }

            Box {
                IconButton(onClick = { menuExpanded = true }, modifier = Modifier.testTag("oci_card_more_${ct.id}")) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = AegisColors.Muted)
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = AegisColors.SurfaceVariant,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.oci_ct_details), color = AegisColors.OnSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Info, null, tint = AegisColors.Cyan) },
                        onClick = { menuExpanded = false; onDetails() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.oci_ct_configure), color = AegisColors.OnSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Tune, null, tint = AegisColors.Cyan) },
                        enabled = !busy,
                        onClick = { menuExpanded = false; onEdit() },
                    )
                    if (running) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.oci_ct_trim), color = AegisColors.OnSurface) },
                            leadingIcon = { Icon(Icons.Rounded.Settings, null, tint = AegisColors.Emerald) },
                            enabled = !busy,
                            onClick = { menuExpanded = false; onTrim() },
                        )
                    }
                    DropdownMenuItem(
                        modifier = Modifier.testTag("oci_card_delete_${ct.id}"),
                        text = { Text(stringResource(R.string.action_delete), color = AegisColors.Red) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = AegisColors.Red) },
                        enabled = !busy && !running,
                        onClick = { menuExpanded = false; showDeleteConfirm = true },
                    )
                }
            }
        }
    }
}

@Composable
fun OciImageCard(
    image: OciImageRecord,
    referencingCount: Int,
    daemonConnected: Boolean,
    busy: Boolean,
    onRun: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        val body = if (referencingCount > 0) {
            stringResource(R.string.confirm_delete_image_refs_body, image.reference, referencingCount)
        } else {
            stringResource(R.string.confirm_delete_image_body, image.reference)
        }
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_image_title),
            message = body,
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_image_${image.id}",
        )
    }

    AegisCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = image.reference, fontSize = 14.sp)
                val mb = String.format(Locale.US, "%.1f MB", image.totalBytes / (1024.0 * 1024.0))
                Text(
                    text = "linux/${image.arch} · ${image.layerDigests.size} layers · $mb",
                    color = AegisColors.Muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (referencingCount > 0) StatusPill("Used ($referencingCount)", AegisColors.Amber)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onRun,
                enabled = daemonConnected && !busy,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 5.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
            ) { Text(stringResource(R.string.oci_ct_run), fontWeight = FontWeight.Bold, fontSize = 12.sp) }
            OutlinedButton(
                modifier = Modifier.testTag("image_delete_${image.id}"),
                onClick = { showDeleteConfirm = true },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
            ) { Text(stringResource(R.string.action_delete), color = AegisColors.Red, fontSize = 12.sp) }
        }
    }
}

@Composable
fun OciVolumeCard(
    volume: OciVolumeConfig,
    referencingNames: List<String>,
    busy: Boolean,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inUse = referencingNames.isNotEmpty()
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_volume_title),
            message = stringResource(R.string.confirm_delete_volume_body, volume.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_volume_${volume.name}",
        )
    }

    AegisCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = volume.name, fontSize = 14.sp)
                Text(
                    text = "${volume.sizeGb} GB persistent volume" +
                        if (inUse) " · ${referencingNames.joinToString(", ")}" else "",
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (inUse) StatusPill("In Use (${referencingNames.size})", AegisColors.Amber)
            OutlinedButton(
                modifier = Modifier.testTag("volume_delete_${volume.name}"),
                onClick = { showDeleteConfirm = true },
                enabled = !busy && !inUse,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    stringResource(R.string.action_delete),
                    color = if (inUse) AegisColors.Muted else AegisColors.Red,
                    fontSize = 12.sp,
                )
            }
        }
    }
}
