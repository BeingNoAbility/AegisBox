package io.github.beingnoability.aegisbox.ui.linux

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.GeneratedSshKeyPair
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.InstanceSshConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.SshKeyTools
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.InstanceSshLiveState
import io.github.beingnoability.aegisbox.ui.SshBusyStage
import io.github.beingnoability.aegisbox.ui.UiText
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.ResizeDiskDialog
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@Composable
internal fun localizedDistroLabel(distro: String): String =
    if (distro == "SAF Custom Rootfs") stringResource(R.string.distro_saf_custom_label) else distro

@Composable
internal fun InstanceRuntimeSummaryCard(cfg: InstanceConfig, live: LiveInstanceStatus?, running: Boolean) {
    val cs = MaterialTheme.colorScheme
    GroupedSettingsCard(title = stringResource(R.string.detail_section_runtime)) {
        Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.detail_disk_summary, localizedDistroLabel(cfg.distro), cfg.sizeGb),
                style = MaterialTheme.typography.bodyMedium.tabular(),
                color = cs.onSurface,
            )
            if (live != null && running) {
                val memMb = live.memoryBytes / (1024 * 1024)
                val gpuText = when (live.gpuModeActive) {
                    "track1_adreno_turnip" -> stringResource(R.string.detail_gpu_turnip)
                    "track2_virgl_venus" -> stringResource(R.string.detail_gpu_virgl)
                    else -> stringResource(R.string.detail_gpu_software)
                }
                val tasksText = stringResource(if (live.taskCount == 1) R.string.host_tasks_one else R.string.host_tasks_other, live.taskCount)
                val ckpt = if (live.overlayActive) " · ${stringResource(R.string.status_snapshot)}" else ""
                Text("$memMb MiB · $tasksText · $gpuText$ckpt", style = MaterialTheme.typography.bodySmall.tabular(), color = cs.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun InstanceDeleteFooterCard(busy: Boolean, onRequestDelete: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    GroupedSettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth().testTag("detail_delete_btn").clickable(enabled = !busy, onClick = onRequestDelete)
                .padding(horizontal = AegisSpacing.lg, vertical = 15.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.detail_delete_instance), style = MaterialTheme.typography.titleSmall, color = if (!busy) cs.error else cs.onSurfaceVariant)
        }
    }
}

@Composable
internal fun InstanceLanguageSection(
    cfg: InstanceConfig,
    resolvedDistroId: String?,
    running: Boolean,
    busy: Boolean,
    isMaintaining: Boolean,
    applyingLocale: Boolean,
    onSelectLocale: (String) -> Unit,
    onApplyLocalePackages: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val normalizedLocale = DistroLocaleScripts.normalizeLocale(cfg.guestLocale)
    val controlsEnabled = !busy && !isMaintaining
    val supportsOfficial = resolvedDistroId != null && DistroLocaleScripts.isFirstPartyLocaleSupported(resolvedDistroId)
    Column(
        modifier = Modifier.fillMaxWidth().testTag("detail_language_section")
            .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.guest_locale_title), style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
        GuestLocaleSegmentedPicker(normalizedLocale, controlsEnabled, onSelectLocale, testTagPrefix = "detail_locale")
        Text("$normalizedLocale · ${stringResource(R.string.guest_locale_apply_note)}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        if (normalizedLocale == DistroLocaleScripts.LOCALE_ZH_CN) {
            if (supportsOfficial) {
                FilledTonalButton(
                    modifier = Modifier.testTag("detail_locale_install_btn"),
                    onClick = onApplyLocalePackages,
                    enabled = running && controlsEnabled,
                    shape = RoundedCornerShape(AegisRadius.control),
                    colors = ButtonDefaults.filledTonalButtonColors(cs.secondaryContainer, cs.onSecondaryContainer),
                ) {
                    if (applyingLocale) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = cs.onSecondaryContainer)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        stringResource(if (applyingLocale) R.string.guest_locale_installing_btn else R.string.guest_locale_install_zh_btn),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!running) {
                    Text(
                        stringResource(R.string.guest_locale_start_first_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.testTag("detail_locale_start_hint"),
                    )
                }
            } else {
                Text(
                    stringResource(R.string.guest_locale_custom_rootfs_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.testTag("detail_locale_custom_hint"),
                )
            }
        }
    }
}

@Composable
internal fun InstanceSshSummaryRow(
    cfg: InstanceConfig,
    sshState: InstanceSshLiveState,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val effectivePort = SshKeyTools.resolveEffectivePort(cfg.id, cfg.ssh.port)
    val activeBind = sshState.activeBind.ifBlank { if (cfg.ssh.bindLan) "0.0.0.0" else "127.0.0.1" }
    val summary = when {
        sshState.stage == SshBusyStage.INSTALLING -> stringResource(R.string.ssh_status_installing)
        sshState.stage == SshBusyStage.STARTING -> stringResource(R.string.ssh_status_starting)
        sshState.running -> stringResource(
            R.string.ssh_status_running_fmt,
            activeBind,
            if (sshState.activePort > 0) sshState.activePort else effectivePort,
        )
        cfg.ssh.enabled && cfg.ssh.authorizedKeys.isEmpty() -> stringResource(R.string.ssh_status_needs_key)
        cfg.ssh.enabled && sshState.installed == false -> stringResource(R.string.ssh_status_not_installed)
        cfg.ssh.enabled -> stringResource(R.string.ssh_status_stopped)
        else -> stringResource(R.string.ssh_status_off)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("detail_ssh_row")
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.ssh_row_title),
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) cs.onSurface else cs.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChoiceChipSection(
    label: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            options.forEach { (key, title) ->
                FilterChip(
                    selected = selectedKey == key,
                    onClick = { onSelect(key) },
                    enabled = enabled,
                    label = { Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

@Composable
internal fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    rowTestTag: String? = null,
    switchTestTag: String? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { if (rowTestTag != null) it.testTag(rowTestTag) else it }
            .padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) cs.onSurface else cs.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = if (switchTestTag != null) Modifier.testTag(switchTestTag) else Modifier,
        )
    }
}

@Composable
internal fun InstanceClipboardSyncRow(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    ToggleRow(
        title = stringResource(R.string.detail_clipboard_sync_title),
        subtitle = stringResource(R.string.detail_clipboard_sync_subtitle),
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
        rowTestTag = "detail_clipboard_sync_row",
        switchTestTag = "detail_clipboard_sync_toggle",
    )
}

@Composable
internal fun ExchangeExportPickerDialog(
    files: List<ExchangeFileEntry>,
    loading: Boolean,
    error: UiText?,
    onRefresh: () -> Unit,
    onSelectFile: (ExchangeFileEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        modifier = Modifier.testTag("exchange_export_picker_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = {
            Text(
                text = stringResource(R.string.detail_export_exchange_title),
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurface,
            )
        },
        text = {
            when {
                loading -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.detail_export_exchange_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
                error != null -> {
                    Text(
                        text = error.asString(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.error,
                    )
                }
                files.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.detail_export_exchange_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        files.forEachIndexed { idx, entry ->
                            if (idx > 0) {
                                HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .testTag("exchange_export_item_${entry.name}")
                                    .clickable { onSelectFile(entry) }
                                    .padding(horizontal = 4.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = entry.name,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = DiskStorageStats.formatFileSize(entry.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRefresh, enabled = !loading) {
                Text(stringResource(R.string.action_refresh))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = cs.onSurfaceVariant)
            }
        },
    )
}

@Composable
internal fun InstanceDetailDialogs(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    hostStorage: HostStorageSnapshot,
    desktopState: DesktopUiState,
    showOciCtlConfirm: Boolean,
    showCreateCheckpointConfirm: Boolean,
    showRollbackConfirm: Boolean,
    showCommitConfirm: Boolean,
    showDeleteConfirm: Boolean,
    showResizeDialog: Boolean,
    showDesktopEnvSheet: Boolean,
    onDismissOciCtl: () -> Unit,
    onConfirmOciCtl: () -> Unit,
    onDismissCreateCheckpoint: () -> Unit,
    onConfirmCreateCheckpoint: () -> Unit,
    onDismissRollback: () -> Unit,
    onConfirmRollback: () -> Unit,
    onDismissCommit: () -> Unit,
    onConfirmCommit: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissResize: () -> Unit,
    onConfirmResize: (Int) -> Unit,
    onDismissDesktopEnv: () -> Unit,
    onProbeDesktops: () -> Unit,
    onSaveDefaultDesktop: (String) -> Unit,
    onInstallOrSwitchDesktop: (String, Boolean) -> Unit,
    onCancelDesktopInstall: () -> Unit,
    resolvedDistroId: String? = null,
    deviceArch: String = VaultPaths.deviceArch(),
    defaultDistroMirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
    showMirrorSheet: Boolean = false,
    mirrorSpeedState: DistroMirrorSpeedUiState = DistroMirrorSpeedUiState(),
    onDismissMirror: () -> Unit = {},
    onLoadCachedMirrorSpeeds: (String) -> Unit = {},
    onRunMirrorSpeedTest: (String, String) -> Unit = { _, _ -> },
    onCancelMirrorSpeedTest: () -> Unit = {},
    onSetInstanceMirror: (String, String) -> Unit = { _, _ -> },
    showSshSheet: Boolean = false,
    sshState: InstanceSshLiveState = InstanceSshLiveState(),
    usedSshPorts: Set<Int> = emptySet(),
    onDismissSsh: () -> Unit = {},
    onProbeSsh: () -> Unit = {},
    onGenerateSshKeyPair: () -> GeneratedSshKeyPair = { SshKeyTools.generateEcdsaP256KeyPair() },
    onSaveAndApplySsh: (InstanceSshConfig) -> Unit = {},
    onStopSsh: () -> Unit = {},
) {
    val semantic = AegisTheme.semantic
    if (showOciCtlConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.detail_oci_cli_confirm_title),
            message = stringResource(R.string.detail_oci_cli_confirm_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_oci_cli_confirm_btn),
            accentColor = semantic.statusPaused,
            onConfirm = onConfirmOciCtl,
            onDismiss = onDismissOciCtl,
            testTagPrefix = "confirm_oci_ctl",
        )
    }
    if (showCreateCheckpointConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.checkpoint_create_confirm_title),
            message = stringResource(R.string.checkpoint_create_confirm_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_create),
            accentColor = semantic.statusPaused,
            onConfirm = onConfirmCreateCheckpoint,
            onDismiss = onDismissCreateCheckpoint,
            testTagPrefix = "confirm_create_checkpoint",
        )
    }
    if (showRollbackConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_rollback_title),
            message = stringResource(R.string.confirm_rollback_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_rollback),
            onConfirm = onConfirmRollback,
            onDismiss = onDismissRollback,
            testTagPrefix = "confirm_rollback",
        )
    }
    if (showCommitConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_commit_title),
            message = stringResource(R.string.confirm_commit_body, cfg.name),
            confirmLabel = stringResource(R.string.detail_snapshot_commit),
            accentColor = semantic.statusPaused,
            onConfirm = onConfirmCommit,
            onDismiss = onDismissCommit,
            testTagPrefix = "confirm_commit",
        )
    }
    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_linux_title),
            message = stringResource(R.string.confirm_delete_linux_body, cfg.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = onConfirmDelete,
            onDismiss = onDismissDelete,
            testTagPrefix = "confirm_delete_instance",
        )
    }
    if (showResizeDialog) {
        ResizeDiskDialog(
            targetName = cfg.name,
            currentGb = cfg.sizeGb,
            safeMaxGb = hostStorage.safeMaxLinuxGb,
            hostAvailBytes = hostStorage.availBytes,
            onDismiss = onDismissResize,
            onConfirm = onConfirmResize,
            testTagPrefix = "detail_resize",
        )
    }
    if (showDesktopEnvSheet) {
        DesktopEnvironmentSheet(
            cfg = cfg,
            running = live?.state == "Running",
            isFrozen = live?.state.equals("frozen", ignoreCase = true),
            daemonConnected = daemonConnected,
            busy = busy,
            desktop = desktopState,
            onProbe = onProbeDesktops,
            onSaveDefaultOnly = onSaveDefaultDesktop,
            onInstallOrSwitch = onInstallOrSwitchDesktop,
            onCancelInstall = onCancelDesktopInstall,
            onDismiss = onDismissDesktopEnv,
        )
    }
    if (showMirrorSheet && resolvedDistroId != null) {
        DistroMirrorPickerSheet(
            distroId = resolvedDistroId,
            arch = deviceArch,
            selectedMirrorId = cfg.packageMirrorId,
            customMirrorUrl = cfg.customMirrorUrl,
            globalDefaultId = defaultDistroMirrorId,
            allowInheritDefault = true,
            allowCustomUrl = true,
            speedState = mirrorSpeedState,
            onLoadCached = { onLoadCachedMirrorSpeeds(resolvedDistroId) },
            onRunSpeedTest = { custom -> onRunMirrorSpeedTest(resolvedDistroId, custom) },
            onCancelSpeedTest = onCancelMirrorSpeedTest,
            onSelectMirror = onSetInstanceMirror,
            onDismiss = onDismissMirror,
        )
    }
    if (showSshSheet) {
        val isRunning = live != null && !live.state.equals("Stopped", ignoreCase = true)
        val isFrozen = live?.state.equals("frozen", ignoreCase = true) == true
        InstanceSshSheet(
            cfg = cfg,
            liveState = sshState,
            isHostRunning = isRunning,
            isHostFrozen = isFrozen,
            daemonConnected = daemonConnected,
            maintenanceBusy = busy || desktopState.desktopInstallInstanceId == cfg.id,
            usedPorts = usedSshPorts,
            onProbe = onProbeSsh,
            onGenerateKeyPair = onGenerateSshKeyPair,
            onSaveAndApply = onSaveAndApplySsh,
            onStopSsh = onStopSsh,
            onDismiss = onDismissSsh,
        )
    }
}
