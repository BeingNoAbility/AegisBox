package com.aegisbox.app.ui.linux

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.MetricChip
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstanceDetailScreen(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    driverProfiles: List<String>,
    daemonConnected: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onSetGpuMode: (String) -> Unit,
    onSetDriverProfile: (String) -> Unit,
    onSetSudoPolicy: (String) -> Unit,
    onCopySudoToken: () -> Unit,
    onSetPowerProfile: (String) -> Unit,
    onToggleAutoStart: () -> Unit,
    onToggleOciCtl: () -> Unit,
    onCreateCheckpoint: () -> Unit,
    onRollbackCheckpoint: () -> Unit,
    onCommitCheckpoint: () -> Unit,
    onSendSafFile: (Uri) -> Unit,
    onTrim: () -> Unit,
    onExportBackup: (Uri) -> Unit,
    onDelete: () -> Unit,
) {
    val running = live != null && live.state != "Stopped"
    var showOciCtlConfirm by remember { mutableStateOf(false) }
    var showRollbackConfirm by remember { mutableStateOf(false) }
    var showCommitConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val safExchangePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendSafFile(uri)
    }
    val safExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) onExportBackup(uri)
    }

    if (showOciCtlConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.detail_oci_cli_confirm_title),
            message = stringResource(R.string.detail_oci_cli_confirm_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_oci_cli_confirm_btn),
            accentColor = AegisColors.Amber,
            onConfirm = {
                showOciCtlConfirm = false
                onToggleOciCtl()
            },
            onDismiss = { showOciCtlConfirm = false },
            testTagPrefix = "confirm_oci_ctl",
        )
    }
    if (showRollbackConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_rollback_title),
            message = stringResource(R.string.confirm_rollback_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_rollback),
            onConfirm = {
                showRollbackConfirm = false
                onRollbackCheckpoint()
            },
            onDismiss = { showRollbackConfirm = false },
            testTagPrefix = "confirm_rollback",
        )
    }
    if (showCommitConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_commit_title),
            message = stringResource(R.string.confirm_commit_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_commit),
            accentColor = AegisColors.Amber,
            onConfirm = {
                showCommitConfirm = false
                onCommitCheckpoint()
            },
            onDismiss = { showCommitConfirm = false },
            testTagPrefix = "confirm_commit",
        )
    }
    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_linux_title),
            message = stringResource(R.string.confirm_delete_linux_body, cfg.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "confirm_delete_instance",
        )
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(cfg.name) },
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
                SectionHeader(stringResource(R.string.detail_section_runtime))
                Text("${cfg.distro} · ${cfg.sizeGb} GB virtual disk", color = AegisColors.Muted, fontSize = 13.sp)
                if (live != null && live.state != "Stopped") {
                    val memMb = live.memoryBytes / (1024 * 1024)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MetricChip("RAM", "$memMb MiB", AegisColors.Cyan)
                        MetricChip("Tasks", live.taskCount.toString(), AegisColors.Emerald)
                        if (live.overlayActive) {
                            MetricChip("Disk", stringResource(R.string.status_snapshot), AegisColors.Amber)
                        }
                    }
                }
            }

            AegisCard {
                SectionHeader(stringResource(R.string.detail_section_config))
                if (running) {
                    Text(stringResource(R.string.detail_stop_to_edit), color = AegisColors.Amber, fontSize = 12.sp)
                }

                ChoiceChipSection(
                    label = stringResource(R.string.detail_gpu_mode),
                    options = listOf(
                        "auto" to stringResource(R.string.detail_gpu_auto),
                        "track1_adreno_turnip" to stringResource(R.string.detail_gpu_turnip),
                        "track2_virgl_venus" to stringResource(R.string.detail_gpu_virgl),
                        "track3_software" to stringResource(R.string.detail_gpu_software),
                    ),
                    selectedKey = cfg.gpuMode,
                    enabled = !running && !busy,
                    onSelect = onSetGpuMode,
                )

                ChoiceChipSection(
                    label = stringResource(R.string.detail_driver_profile),
                    options = listOf("" to stringResource(R.string.detail_driver_default)) +
                        driverProfiles.map { it to it },
                    selectedKey = cfg.driverProfile,
                    enabled = !running && !busy,
                    onSelect = onSetDriverProfile,
                )

                ChoiceChipSection(
                    label = stringResource(R.string.detail_sudo_policy),
                    options = listOf(
                        "passwordless" to stringResource(R.string.detail_sudo_passwordless),
                        "require_token" to stringResource(R.string.detail_sudo_token),
                        "disabled" to stringResource(R.string.detail_sudo_disabled),
                    ),
                    selectedKey = cfg.sudoPolicy,
                    enabled = !running && !busy,
                    onSelect = onSetSudoPolicy,
                )

                if (cfg.sudoPolicy == "require_token") {
                    OutlinedButton(onClick = onCopySudoToken) {
                        Text(stringResource(R.string.detail_copy_sudo_token), color = AegisColors.Emerald)
                    }
                }

                ChoiceChipSection(
                    label = stringResource(R.string.detail_power_profile),
                    options = listOf(
                        "balanced" to stringResource(R.string.detail_power_balanced),
                        "performance" to stringResource(R.string.detail_power_performance),
                        "server" to stringResource(R.string.detail_power_server),
                    ),
                    selectedKey = cfg.powerProfile,
                    enabled = !busy,
                    onSelect = onSetPowerProfile,
                )

                ToggleRow(
                    title = stringResource(R.string.detail_autostart_title),
                    subtitle = stringResource(R.string.detail_autostart_subtitle),
                    checked = cfg.autoStart,
                    enabled = !busy,
                    onCheckedChange = { onToggleAutoStart() },
                )

                ToggleRow(
                    title = stringResource(R.string.detail_oci_cli_title),
                    subtitle = stringResource(R.string.detail_oci_cli_subtitle),
                    checked = cfg.enableOciCtl,
                    enabled = !running && !busy,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable) showOciCtlConfirm = true else onToggleOciCtl()
                    },
                )
            }

            AegisCard {
                SectionHeader(stringResource(R.string.detail_section_snapshots))
                Text(
                    text = if (cfg.hasCheckpoint) stringResource(R.string.detail_snapshot_active_desc)
                    else stringResource(R.string.detail_snapshot_idle_desc),
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                )
                if (!cfg.hasCheckpoint) {
                    Button(
                        onClick = onCreateCheckpoint,
                        enabled = daemonConnected && !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AegisColors.Amber,
                            contentColor = AegisColors.Bg,
                        ),
                    ) {
                        Text(stringResource(R.string.detail_snapshot_create), fontWeight = FontWeight.Bold)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            modifier = Modifier
                                .weight(1f)
                                .testTag("detail_rollback_btn"),
                            onClick = { showRollbackConfirm = true },
                            enabled = daemonConnected && !busy,
                        ) {
                            Text(
                                stringResource(R.string.detail_snapshot_rollback),
                                color = AegisColors.Red,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            modifier = Modifier
                                .weight(1f)
                                .testTag("detail_commit_btn"),
                            onClick = { showCommitConfirm = true },
                            enabled = daemonConnected && !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AegisColors.Emerald,
                                contentColor = AegisColors.Bg,
                            ),
                        ) {
                            Text(
                                stringResource(R.string.detail_snapshot_commit),
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            AegisCard {
                SectionHeader(stringResource(R.string.detail_section_storage))
                Text(stringResource(R.string.detail_exchange_hint), color = AegisColors.Muted, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { safExchangePicker.launch(arrayOf("*/*")) },
                        enabled = running && !busy,
                    ) {
                        Text(stringResource(R.string.linux_menu_send_file), color = AegisColors.Cyan)
                    }
                    OutlinedButton(
                        onClick = onTrim,
                        enabled = running && !busy,
                    ) {
                        Text(stringResource(R.string.detail_trim_btn))
                    }
                    OutlinedButton(
                        onClick = { safExportPicker.launch("${cfg.name}.abox") },
                        enabled = daemonConnected && !busy && !running && !cfg.hasCheckpoint,
                    ) {
                        Text(stringResource(R.string.detail_export_btn), color = AegisColors.Emerald)
                    }
                }
                if (cfg.hasCheckpoint) {
                    Text(stringResource(R.string.detail_export_snapshot_hint), color = AegisColors.Amber, fontSize = 11.sp)
                }
            }

            AegisCard(
                containerColor = AegisColors.DangerSurface,
                borderColor = AegisColors.Red.copy(alpha = 0.5f),
            ) {
                SectionHeader(stringResource(R.string.detail_danger_zone))
                Button(
                    modifier = Modifier.testTag("detail_delete_btn"),
                    onClick = { showDeleteConfirm = true },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AegisColors.Red,
                        contentColor = AegisColors.Bg,
                    ),
                ) {
                    Text(stringResource(R.string.detail_delete_instance), fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ChoiceChipSection(
    label: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = AegisColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEach { (key, title) ->
                FilterChip(
                    selected = selectedKey == key,
                    onClick = { onSelect(key) },
                    enabled = enabled,
                    label = { Text(title, fontSize = 12.sp) },
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = AegisColors.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = AegisColors.Muted, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
