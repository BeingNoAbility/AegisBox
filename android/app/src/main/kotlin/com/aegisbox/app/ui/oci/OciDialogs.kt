package com.aegisbox.app.ui.oci

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.MetricChip
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@Composable
fun PullOciImageDialog(
    onDismiss: () -> Unit,
    onPull: (String) -> Unit,
) {
    var ref by remember { mutableStateOf("nginx:alpine") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AegisColors.Surface,
        title = { Text(stringResource(R.string.oci_pull_title), color = AegisColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.oci_pull_desc), color = AegisColors.Muted, fontSize = 12.sp)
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
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.oci_pull_label), fontSize = 12.sp) },
                    colors = aegisTextFieldColors(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (ref.isNotBlank()) onPull(ref.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
            ) {
                Text(stringResource(R.string.oci_action_pull), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = AegisColors.Muted)
            }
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
) {
    var name by remember { mutableStateOf("data_vol") }
    var sizeGb by remember { mutableIntStateOf(2) }
    val trimmed = name.trim()
    val validName = isValidOciVolumeName(trimmed)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AegisColors.Surface,
        title = { Text(stringResource(R.string.oci_volume_title), color = AegisColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.oci_volume_desc), color = AegisColors.Muted, fontSize = 12.sp)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth().testTag("create_volume_name_input"),
                    singleLine = true,
                    isError = !validName,
                    label = { Text(stringResource(R.string.oci_volume_label), fontSize = 12.sp) },
                    colors = aegisTextFieldColors(),
                )
                if (!validName) {
                    Text(
                        text = stringResource(R.string.oci_volume_name_invalid),
                        color = AegisColors.Red,
                        fontSize = 11.sp,
                        modifier = Modifier.testTag("create_volume_name_error"),
                    )
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(1, 2, 4, 8, 16, 32).forEach { gb ->
                        FilterChip(
                            selected = sizeGb == gb,
                            onClick = { sizeGb = gb },
                            label = { Text("$gb GB", fontSize = 11.sp) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("create_volume_confirm_btn"),
                onClick = { if (validName) onCreate(trimmed, sizeGb) },
                enabled = validName,
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
            ) {
                Text(stringResource(R.string.oci_action_create_volume), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = AegisColors.Muted)
            }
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
    val context = LocalContext.current
    val running = live != null && live.state == "Running"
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
            testTagPrefix = "detail_delete_ct_${ct.id}",
        )
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(ct.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = AegisColors.OnSurface,
                        )
                    }
                },
                actions = {
                    StatusPill(
                        text = if (running) stringResource(R.string.status_running)
                        else stringResource(R.string.status_stopped),
                        color = if (running) AegisColors.Emerald else AegisColors.Muted,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AegisCard {
                SectionHeader(stringResource(R.string.oci_detail_title))
                Text(ct.imageRef, color = AegisColors.Cyan, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val ramLim = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else "Auto"
                    if (live != null && live.state == "Running") {
                        MetricChip("RAM", "${live.memoryBytes / (1024 * 1024)} / $ramLim", AegisColors.Cyan)
                        MetricChip("Tasks", live.taskCount.toString(), AegisColors.Emerald)
                    } else {
                        MetricChip("Memory", ramLim, AegisColors.Cyan)
                    }
                    MetricChip("Disk", "${ct.sizeGb} GB", AegisColors.OnSurface)
                    MetricChip("Restart", ct.restartPolicy, AegisColors.Amber)
                    live?.ociHealthStatus?.let { MetricChip("Health", it, AegisColors.Emerald) }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!running) {
                        Button(
                            onClick = onStart,
                            enabled = daemonConnected && !busy,
                            colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                        ) { Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.Bold) }
                    } else {
                        OutlinedButton(onClick = onStop) {
                            Text(stringResource(R.string.linux_action_stop), color = AegisColors.Red)
                        }
                        OutlinedButton(onClick = onRestart, enabled = daemonConnected && !busy) {
                            Text(stringResource(R.string.oci_ct_restart), color = AegisColors.Amber)
                        }
                        Button(
                            onClick = onShell,
                            colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                        ) { Text(stringResource(R.string.oci_ct_shell), fontWeight = FontWeight.Bold) }
                    }
                    OutlinedButton(onClick = onLogs) { Text(stringResource(R.string.oci_ct_logs)) }
                    OutlinedButton(onClick = onEdit, enabled = !busy) {
                        Text(stringResource(R.string.oci_ct_configure), color = AegisColors.Cyan)
                    }
                    if (running) {
                        OutlinedButton(onClick = onTrim, enabled = !busy) {
                            Text(stringResource(R.string.oci_ct_trim))
                        }
                    }
                }
            }

            if (ct.ports.isNotEmpty()) {
                AegisCard {
                    SectionHeader("Published Ports", ct.ports.size)
                    Text(stringResource(R.string.oci_ct_open_port_hint), color = AegisColors.Muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ct.ports.forEach { p ->
                            val bind = if (p.bindLan) "0.0.0.0" else "127.0.0.1"
                            val isTcp = p.protocol.equals("tcp", ignoreCase = true)
                            StatusPill(
                                text = "$bind:${p.hostPort} → ${p.containerPort}/${p.protocol}",
                                color = if (p.bindLan) AegisColors.Amber else AegisColors.Cyan,
                                onClick = if (isTcp) {
                                    {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${p.hostPort}")),
                                            )
                                        }
                                    }
                                } else null,
                            )
                        }
                    }
                }
            }

            if (ct.volumes.isNotEmpty()) {
                AegisCard {
                    SectionHeader("Mounted Volumes", ct.volumes.size)
                    ct.volumes.forEach { v ->
                        Text(
                            "${v.volumeName} → ${v.targetPath}${if (v.readOnly) " (read-only)" else ""}",
                            color = AegisColors.OnSurface,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            if (ct.env.isNotEmpty() || ct.secretEnvKeys.isNotEmpty()) {
                AegisCard {
                    SectionHeader("Environment & Encrypted Secrets")
                    ct.secretEnvKeys.forEach { key ->
                        Text("$key = •••••••• (encrypted)", color = AegisColors.Emerald, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    ct.env.forEach { entry ->
                        Text(entry, color = AegisColors.OnSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }

            AegisCard {
                SectionHeader("Runtime Metadata")
                val netLabel = if (ct.networkMode == "isolated_net_ns") "Isolated Network" else "Host Network"
                Text("Network: $netLabel", color = AegisColors.Muted, fontSize = 12.sp)
                if (!ct.podId.isNullOrBlank()) {
                    Text("Pod: ${ct.podId} (${ct.serviceName ?: ct.name})", color = AegisColors.Cyan, fontSize = 12.sp)
                }
                Text("UID Block: ${ct.ociUidBase}..${ct.ociUidBase + 99}", color = AegisColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                if (ct.workingDir.isNotBlank()) {
                    Text("Working Dir: ${ct.workingDir}", color = AegisColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
                if (ct.cmd.isNotEmpty()) {
                    Text("Command: ${formatPosixArgv(ct.cmd)}", color = AegisColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            }

            AegisCard(
                containerColor = AegisColors.DangerSurface,
                borderColor = AegisColors.Red.copy(alpha = 0.5f),
            ) {
                SectionHeader(stringResource(R.string.detail_danger_zone))
                Button(
                    modifier = Modifier.testTag("detail_delete_ct_btn"),
                    onClick = { showDeleteConfirm = true },
                    enabled = !busy && !running,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Red, contentColor = AegisColors.Bg),
                ) {
                    Text(stringResource(R.string.action_delete), fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
