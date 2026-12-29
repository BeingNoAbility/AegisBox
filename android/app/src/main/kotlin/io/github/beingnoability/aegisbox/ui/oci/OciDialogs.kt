package io.github.beingnoability.aegisbox.ui.oci

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.DiskCapacitySelector
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.MetricChip
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors

@Composable
fun PullOciImageDialog(
    onDismiss: () -> Unit,
    onPull: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var ref by remember { mutableStateOf("nginx:alpine") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = { Text(stringResource(R.string.oci_pull_title), style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.oci_pull_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("nginx:alpine", "redis:7-alpine", "postgres:16-alpine", "alpine:3.21").forEach { preset ->
                        FilterChip(
                            selected = ref == preset,
                            onClick = { ref = preset },
                            label = { Text(preset, fontSize = 11.sp) },
                        )
                    }
                }
                OutlinedTextField(
                    value = ref,
                    onValueChange = { ref = it },
                    modifier = Modifier.fillMaxWidth().testTag("oci_pull_ref_input"),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                    ),
                    shape = RoundedCornerShape(AegisRadius.control),
                    label = { Text(stringResource(R.string.oci_pull_label), fontSize = 12.sp) },
                    colors = aegisTextFieldColors(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (ref.isNotBlank()) onPull(ref.trim()) },
                shape = RoundedCornerShape(AegisRadius.control),
            ) { Text(stringResource(R.string.oci_action_pull), fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant) }
        },
    )
}

private val OCI_VOLUME_NAME_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")

internal fun isValidOciVolumeName(raw: String): Boolean =
    OCI_VOLUME_NAME_REGEX.matches(raw.trim())

@Composable
fun CreateVolumeDialog(
    onDismiss: () -> Unit,
    onCreate: (String, Int) -> Unit,
    hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
) {
    val cs = MaterialTheme.colorScheme
    var name by remember { mutableStateOf("data_vol") }
    var sizeGb by remember(hostStorage.defaultVolumeDiskGb) { mutableIntStateOf(hostStorage.defaultVolumeDiskGb) }
    var diskSizeValid by remember { mutableStateOf(true) }
    val trimmed = name.trim()
    val validName = isValidOciVolumeName(trimmed)
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = { Text(stringResource(R.string.oci_volume_title), style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.oci_volume_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth().testTag("create_volume_name_input"),
                    singleLine = true,
                    isError = !validName,
                    shape = RoundedCornerShape(AegisRadius.control),
                    label = { Text(stringResource(R.string.oci_volume_label), fontSize = 12.sp) },
                    colors = aegisTextFieldColors(),
                )
                if (!validName) {
                    Text(
                        text = stringResource(R.string.oci_volume_name_invalid),
                        color = cs.error,
                        fontSize = 11.sp,
                        modifier = Modifier.testTag("create_volume_name_error"),
                    )
                }
                DiskCapacitySelector(
                    sizeGb = sizeGb,
                    minGb = DiskStorageStats.OCI_VOLUME_MIN_GB,
                    safeMaxGb = hostStorage.safeMaxVolumeGb,
                    hostAvailBytes = hostStorage.availBytes,
                    presets = listOf(2, 8, 32),
                    onSelectGb = { sizeGb = it },
                    showReassurance = true,
                    testTagPrefix = "vol_disk",
                    onValidityChanged = { diskSizeValid = it },
                )
            }
        },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("create_volume_confirm_btn"),
                onClick = { if (validName && diskSizeValid) onCreate(trimmed, sizeGb) },
                enabled = validName && diskSizeValid,
                shape = RoundedCornerShape(AegisRadius.control),
            ) { Text(stringResource(R.string.oci_action_create_volume), fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OciContainerDetailScreen(
    ct: OciContainerConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onShell: () -> Unit,
    onLogs: () -> Unit,
    onEdit: () -> Unit,
    onTrim: () -> Unit,
    onDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val running = live != null && live.state == "Running"
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_ct_title),
            message = stringResource(R.string.confirm_delete_ct_body, ct.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "detail_delete_ct_${ct.id}",
        )
    }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(ct.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                actions = {
                    StatusPill(
                        text = if (running) stringResource(R.string.status_running) else stringResource(R.string.status_stopped),
                        color = if (running) semantic.statusRunning else cs.onSurfaceVariant,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            GroupedSettingsCard(title = stringResource(R.string.oci_detail_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(ct.imageRef, color = cs.onSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val ramLim = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else stringResource(R.string.oci_mem_auto)
                        if (live != null && live.state == "Running") {
                            MetricChip(stringResource(R.string.metric_ram), "${live.memoryBytes / (1024 * 1024)} / $ramLim")
                            MetricChip(stringResource(R.string.metric_tasks), live.taskCount.toString())
                        } else {
                            MetricChip(stringResource(R.string.metric_memory), ramLim)
                        }
                        MetricChip(stringResource(R.string.metric_disk), "${ct.sizeGb} GB")
                        val restartLabel = when (ct.restartPolicy) {
                            "on_failure" -> stringResource(R.string.oci_restart_on_failure)
                            "unless_stopped" -> stringResource(R.string.oci_restart_unless_stopped)
                            else -> stringResource(R.string.oci_restart_no)
                        }
                        MetricChip(stringResource(R.string.metric_restart), restartLabel)
                        live?.ociHealthStatus?.let { h ->
                            val hText = when (h) {
                                "healthy" -> stringResource(R.string.oci_health_healthy)
                                "unhealthy" -> stringResource(R.string.oci_health_unhealthy)
                                else -> stringResource(R.string.oci_health_starting)
                            }
                            MetricChip(stringResource(R.string.metric_health), hText)
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!running) {
                            Button(onClick = onStart, enabled = daemonConnected && !busy, shape = btnShape) {
                                Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            FilledTonalButton(onClick = onShell, shape = btnShape, colors = tonalColors) {
                                Text(stringResource(R.string.oci_ct_shell), fontWeight = FontWeight.Medium)
                            }
                            FilledTonalButton(onClick = onRestart, enabled = daemonConnected && !busy, shape = btnShape, colors = tonalColors) {
                                Text(stringResource(R.string.oci_ct_restart))
                            }
                            FilledTonalButton(onClick = onStop, shape = btnShape, colors = tonalColors) {
                                Text(stringResource(R.string.linux_action_stop))
                            }
                        }
                        FilledTonalButton(onClick = onLogs, shape = btnShape, colors = tonalColors) {
                            Text(stringResource(R.string.oci_ct_logs))
                        }
                        FilledTonalButton(onClick = onEdit, enabled = !busy, shape = btnShape, colors = tonalColors) {
                            Text(stringResource(R.string.oci_ct_configure))
                        }
                        FilledTonalButton(onClick = onTrim, enabled = daemonConnected && !busy, shape = btnShape, colors = tonalColors) {
                            Text(stringResource(R.string.oci_ct_trim))
                        }
                    }
                }
            }

            if (ct.ports.isNotEmpty()) {
                GroupedSettingsCard(title = stringResource(R.string.oci_section_ports)) {
                    Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (running) {
                            Text(stringResource(R.string.oci_ct_open_port_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ct.ports.forEach { p ->
                                val bind = if (p.bindLan) "0.0.0.0" else "127.0.0.1"
                                val isTcp = p.protocol.equals("tcp", ignoreCase = true)
                                StatusPill(
                                    text = "$bind:${p.hostPort} → ${p.containerPort}/${p.protocol}",
                                    color = if (p.bindLan) semantic.statusPaused else cs.onSurfaceVariant,
                                    showDot = p.bindLan,
                                    onClick = if (running && isTcp) {
                                        { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${p.hostPort}"))) } }
                                    } else null,
                                )
                            }
                        }
                    }
                }
            }

            if (ct.volumes.isNotEmpty()) {
                GroupedSettingsCard(title = stringResource(R.string.oci_section_volumes)) {
                    Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val roSuffix = stringResource(R.string.oci_mount_readonly)
                        ct.volumes.forEach { v ->
                            Text(
                                "${v.volumeName} → ${v.targetPath}${if (v.readOnly) roSuffix else ""}",
                                color = cs.onSurface,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }

            if (ct.env.isNotEmpty() || ct.secretEnvKeys.isNotEmpty()) {
                GroupedSettingsCard(title = stringResource(R.string.oci_section_env)) {
                    Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ct.secretEnvKeys.forEach { key ->
                            Text(
                                stringResource(R.string.oci_secret_masked, key),
                                color = semantic.statusRunning,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            )
                        }
                        ct.env.forEach { entry ->
                            Text(entry, color = cs.onSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        }
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.oci_section_runtime_meta)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val netLabel = stringResource(if (ct.networkMode == "isolated_net_ns") R.string.oci_net_isolated else R.string.oci_net_host)
                    Text(stringResource(R.string.oci_meta_network, netLabel), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (!ct.podId.isNullOrBlank()) {
                        Text(stringResource(R.string.oci_meta_pod, ct.podId.removePrefix("pod_"), ct.serviceName ?: ct.name), style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                    }
                    Text(
                        stringResource(R.string.oci_meta_uid_block, ct.ociUidBase, ct.ociUidBase + 99),
                        color = cs.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    if (ct.workingDir.isNotBlank()) {
                        Text(stringResource(R.string.oci_meta_workdir, ct.workingDir), color = cs.onSurfaceVariant, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    if (ct.cmd.isNotEmpty()) {
                        Text(stringResource(R.string.oci_meta_command, formatPosixArgv(ct.cmd)), color = cs.onSurfaceVariant, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("detail_delete_ct_btn")
                        .clickable(enabled = !busy && !running) { showDeleteConfirm = true }
                        .padding(horizontal = AegisSpacing.lg, vertical = 15.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.action_delete),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (!busy && !running) cs.error else cs.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
