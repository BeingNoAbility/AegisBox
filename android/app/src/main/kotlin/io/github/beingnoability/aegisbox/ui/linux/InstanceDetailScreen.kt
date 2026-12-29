package io.github.beingnoability.aegisbox.ui.linux

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.DiskUsageMeter
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.ResizeDiskDialog
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    diskUsage: DiskUsageInfo? = null,
    hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
    commitNeedsBaseExpand: Boolean = false,
    onResizeDisk: (Int) -> Unit = {},
    desktopState: DesktopUiState = DesktopUiState(),
    onProbeDesktops: () -> Unit = {},
    onSaveDefaultDesktop: (String) -> Unit = {},
    onInstallOrSwitchDesktop: (String, Boolean) -> Unit = { _, _ -> },
    onCancelDesktopInstall: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val running = live != null && live.state != "Stopped"
    var showOciCtlConfirm by remember { mutableStateOf(false) }
    var showRollbackConfirm by remember { mutableStateOf(false) }
    var showCommitConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showResizeDialog by remember { mutableStateOf(false) }
    var showDesktopEnvSheet by remember { mutableStateOf(false) }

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
            accentColor = semantic.statusPaused,
            onConfirm = { showOciCtlConfirm = false; onToggleOciCtl() },
            onDismiss = { showOciCtlConfirm = false },
            testTagPrefix = "confirm_oci_ctl",
        )
    }
    if (showRollbackConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_rollback_title),
            message = stringResource(R.string.confirm_rollback_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_rollback),
            onConfirm = { showRollbackConfirm = false; onRollbackCheckpoint() },
            onDismiss = { showRollbackConfirm = false },
            testTagPrefix = "confirm_rollback",
        )
    }
    if (showCommitConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_commit_title),
            message = stringResource(R.string.confirm_commit_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_commit),
            accentColor = semantic.statusPaused,
            onConfirm = { showCommitConfirm = false; onCommitCheckpoint() },
            onDismiss = { showCommitConfirm = false },
            testTagPrefix = "confirm_commit",
        )
    }
    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_linux_title),
            message = stringResource(R.string.confirm_delete_linux_body, cfg.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "confirm_delete_instance",
        )
    }
    if (showResizeDialog) {
        ResizeDiskDialog(
            targetName = cfg.name,
            currentGb = cfg.sizeGb,
            safeMaxGb = hostStorage.safeMaxLinuxGb,
            hostAvailBytes = hostStorage.availBytes,
            onDismiss = { showResizeDialog = false },
            onConfirm = { newGb ->
                showResizeDialog = false
                onResizeDisk(newGb)
            },
            testTagPrefix = "detail_resize",
        )
    }
    if (showDesktopEnvSheet) {
        DesktopEnvironmentSheet(
            cfg = cfg,
            running = live?.state == "Running",
            isFrozen = live?.state == "Frozen",
            daemonConnected = daemonConnected,
            busy = busy,
            desktop = desktopState,
            onProbe = onProbeDesktops,
            onSaveDefaultOnly = onSaveDefaultDesktop,
            onInstallOrSwitch = onInstallOrSwitchDesktop,
            onCancelInstall = onCancelDesktopInstall,
            onDismiss = { showDesktopEnvSheet = false },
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
                title = { SingleLineTitle(cfg.name) },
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
            GroupedSettingsCard(title = stringResource(R.string.detail_section_runtime)) {
                Column(
                    modifier = Modifier.padding(AegisSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.detail_disk_summary, cfg.distro, cfg.sizeGb),
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                        color = cs.onSurface,
                    )
                    if (live != null && live.state != "Stopped") {
                        val memMb = live.memoryBytes / (1024 * 1024)
                        val gpuText = when (live.gpuModeActive) {
                            "track1_adreno_turnip" -> stringResource(R.string.detail_gpu_turnip)
                            "track2_virgl_venus" -> stringResource(R.string.detail_gpu_virgl)
                            else -> stringResource(R.string.detail_gpu_software)
                        }
                        val ckpt = if (live.overlayActive) " · ${stringResource(R.string.status_snapshot)}" else ""
                        Text(
                            text = stringResource(R.string.linux_card_metrics_tasks, memMb, live.taskCount, gpuText) + ckpt,
                            style = MaterialTheme.typography.bodySmall.tabular(),
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.detail_section_config)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("detail_desktop_env_row")
                        .clickable { showDesktopEnvSheet = true }
                        .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.detail_desktop_row_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = cs.onSurface,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            UiMessageMapper.desktopProfileName(cfg.desktopProfile).asString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                    )
                }
                SettingsHairlineDivider()
                Column(
                    modifier = Modifier.padding(AegisSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (running) {
                        Text(
                            stringResource(R.string.detail_stop_to_edit),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.statusPaused,
                        )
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
                        options = listOf("" to stringResource(R.string.detail_driver_default)) + driverProfiles.map { it to it },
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
                        FilledTonalButton(onClick = onCopySudoToken, shape = btnShape, colors = tonalColors) {
                            Text(stringResource(R.string.detail_copy_sudo_token))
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
                }
                SettingsHairlineDivider()
                ToggleRow(
                    title = stringResource(R.string.detail_autostart_title),
                    subtitle = stringResource(R.string.detail_autostart_subtitle),
                    checked = cfg.autoStart,
                    enabled = !busy,
                    onCheckedChange = { onToggleAutoStart() },
                )
                SettingsHairlineDivider()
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

            GroupedSettingsCard(title = stringResource(R.string.detail_section_snapshots)) {
                Column(
                    modifier = Modifier.padding(AegisSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (cfg.hasCheckpoint) stringResource(R.string.detail_snapshot_active_desc)
                        else stringResource(R.string.detail_snapshot_idle_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                    if (!cfg.hasCheckpoint) {
                        FilledTonalButton(
                            onClick = onCreateCheckpoint,
                            enabled = daemonConnected && !busy,
                            shape = btnShape,
                            colors = tonalColors,
                        ) {
                            Text(stringResource(R.string.detail_snapshot_create), fontWeight = FontWeight.Medium)
                        }
                    } else {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f).testTag("detail_rollback_btn"),
                                onClick = { showRollbackConfirm = true },
                                enabled = daemonConnected && !busy,
                                shape = btnShape,
                                border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                            ) {
                                Text(
                                    stringResource(R.string.detail_snapshot_rollback),
                                    color = cs.error,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Button(
                                modifier = Modifier.weight(1f).testTag("detail_commit_btn"),
                                onClick = { showCommitConfirm = true },
                                enabled = daemonConnected && !busy,
                                shape = btnShape,
                            ) {
                                Text(
                                    stringResource(R.string.detail_snapshot_commit),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.detail_section_storage)) {
                Column(
                    modifier = Modifier.padding(AegisSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val deltaBytes = diskUsage?.deltaAllocatedBytes ?: 0L
                    val usageCaption = buildString {
                        append(stringResource(R.string.disk_detail_auto_reclaim_hint))
                        if (cfg.hasCheckpoint && deltaBytes > 0L) {
                            append(" · ")
                            append(stringResource(R.string.disk_detail_delta_used_fmt, DiskStorageStats.formatBytes(deltaBytes)))
                        }
                    }
                    DiskUsageMeter(
                        allocatedBytes = diskUsage?.allocatedBytes ?: 0L,
                        logicalGb = cfg.sizeGb,
                        deltaAllocatedBytes = deltaBytes,
                        caption = usageCaption,
                    )
                    Text(stringResource(R.string.detail_exchange_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    val expandAllowed = daemonConnected && !busy && !running && hostStorage.hasResize2fs &&
                        (!cfg.hasCheckpoint || commitNeedsBaseExpand)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            modifier = Modifier.testTag("detail_resize_btn"),
                            onClick = { showResizeDialog = true },
                            enabled = expandAllowed,
                            shape = btnShape,
                            colors = tonalColors,
                        ) {
                            Text(
                                stringResource(
                                    if (cfg.hasCheckpoint && commitNeedsBaseExpand) R.string.disk_detail_expand_base_recovery
                                    else R.string.disk_detail_resize_btn,
                                ),
                            )
                        }
                        FilledTonalButton(
                            modifier = Modifier.testTag("detail_trim_btn"),
                            onClick = onTrim,
                            enabled = daemonConnected && !busy,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.detail_trim_btn)) }
                        FilledTonalButton(
                            onClick = { safExchangePicker.launch(arrayOf("*/*")) },
                            enabled = running && !busy,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.linux_menu_send_file)) }
                        FilledTonalButton(
                            onClick = { safExportPicker.launch("${cfg.name}.abox") },
                            enabled = daemonConnected && !busy && !running && !cfg.hasCheckpoint,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.detail_export_btn)) }
                    }
                    when {
                        !hostStorage.hasResize2fs -> Text(
                            stringResource(R.string.disk_detail_resize_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                        running -> Text(
                            stringResource(R.string.disk_detail_stop_to_expand),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                        cfg.hasCheckpoint && !commitNeedsBaseExpand -> Text(
                            stringResource(R.string.disk_detail_checkpoint_expand_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.statusPaused,
                        )
                    }
                    if (cfg.hasCheckpoint) {
                        Text(
                            stringResource(R.string.detail_export_snapshot_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.statusPaused,
                        )
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("detail_delete_btn")
                        .clickable(enabled = !busy) { showDeleteConfirm = true }
                        .padding(horizontal = AegisSpacing.lg, vertical = 15.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.detail_delete_instance),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (!busy) cs.error else cs.onSurfaceVariant,
                    )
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
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEach { (key, title) ->
                FilterChip(
                    selected = selectedKey == key,
                    onClick = { onSelect(key) },
                    enabled = enabled,
                    label = { Text(title, style = MaterialTheme.typography.labelMedium) },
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
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
