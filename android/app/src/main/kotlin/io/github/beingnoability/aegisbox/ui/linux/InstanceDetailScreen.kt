package io.github.beingnoability.aegisbox.ui.linux

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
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
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.UiText
import io.github.beingnoability.aegisbox.ui.UsbDeviceUiInfo
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.DiskUsageMeter
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.InstanceUsbSummaryRow
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme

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
    exchangeFiles: List<ExchangeFileEntry> = emptyList(),
    exchangeFilesLoading: Boolean = false,
    exchangeFilesError: UiText? = null,
    onListExchangeFiles: () -> Unit = {},
    onExportExchangeFile: (String, Uri) -> Unit = { _, _ -> },
    deviceArch: String = VaultPaths.deviceArch(),
    defaultDistroMirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
    mirrorSpeedState: DistroMirrorSpeedUiState = DistroMirrorSpeedUiState(),
    onLoadCachedMirrorSpeeds: (String) -> Unit = {},
    onRunMirrorSpeedTest: (String, String) -> Unit = { _, _ -> },
    onCancelMirrorSpeedTest: () -> Unit = {},
    onSetInstanceMirror: (String, String) -> Unit = { _, _ -> },
    sshState: InstanceSshLiveState = InstanceSshLiveState(),
    usedSshPorts: Set<Int> = emptySet(),
    onProbeSsh: () -> Unit = {},
    onGenerateSshKeyPair: () -> GeneratedSshKeyPair = { SshKeyTools.generateEcdsaP256KeyPair() },
    onSaveAndApplySsh: (InstanceSshConfig) -> Unit = {},
    onStopSsh: () -> Unit = {},
    onToggleClipboardSync: (Boolean) -> Unit = {},
    localeApplying: Boolean = false,
    onSetGuestLocale: (String) -> Unit = {},
    onApplyLocalePackages: () -> Unit = {},
    hostHasIpv6: Boolean = false,
    onSetNetworkMode: (String) -> Unit = {},
    usbDevices: List<UsbDeviceUiInfo> = emptyList(),
    onOpenUsbDevices: () -> Unit = {},
    supportsOfficialTurnip: Boolean = false,
    officialTurnipVersion: String? = null,
    onOpenGraphicsDrivers: () -> Unit = {},
    onShowMessage: ((String) -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val running = live != null && !live.state.equals("Stopped", ignoreCase = true)
    val frozen = live?.state.equals("frozen", ignoreCase = true)
    val activeRunning = running && !frozen
    var advancedExpanded by rememberSaveable(cfg.id) { mutableStateOf(false) }
    var showOciCtlConfirm by remember { mutableStateOf(false) }
    var showCreateCheckpointConfirm by remember { mutableStateOf(false) }
    var showRollbackConfirm by remember { mutableStateOf(false) }
    var showCommitConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showResizeDialog by remember { mutableStateOf(false) }
    var showDesktopEnvSheet by remember { mutableStateOf(false) }
    var showMirrorSheet by remember { mutableStateOf(false) }
    var showSshSheet by remember { mutableStateOf(false) }
    var showExchangeExportDialog by remember { mutableStateOf(false) }
    var pendingExportFilename by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(cfg.id, activeRunning, cfg.ssh.enabled) { if (activeRunning && cfg.ssh.enabled) onProbeSsh() }
    val resolvedDistroId = remember(cfg.distroId, cfg.distro) { DistroMirrorCatalog.resolveDistroId(cfg.distroId, cfg.distro) }

    val safExchangePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(onSendSafFile) }
    val safExchangeExportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val filename = pendingExportFilename
        pendingExportFilename = null
        if (uri != null && !filename.isNullOrBlank()) onExportExchangeFile(filename, uri)
    }
    val safExportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) onExportBackup(uri)
    }

    InstanceDetailDialogs(
        cfg = cfg, live = live, daemonConnected = daemonConnected, busy = busy, hostStorage = hostStorage, desktopState = desktopState,
        showOciCtlConfirm = showOciCtlConfirm, showCreateCheckpointConfirm = showCreateCheckpointConfirm,
        showRollbackConfirm = showRollbackConfirm, showCommitConfirm = showCommitConfirm,
        showDeleteConfirm = showDeleteConfirm, showResizeDialog = showResizeDialog, showDesktopEnvSheet = showDesktopEnvSheet,
        onDismissOciCtl = { showOciCtlConfirm = false }, onConfirmOciCtl = { showOciCtlConfirm = false; onToggleOciCtl() },
        onDismissCreateCheckpoint = { showCreateCheckpointConfirm = false }, onConfirmCreateCheckpoint = { showCreateCheckpointConfirm = false; onCreateCheckpoint() },
        onDismissRollback = { showRollbackConfirm = false }, onConfirmRollback = { showRollbackConfirm = false; onRollbackCheckpoint() },
        onDismissCommit = { showCommitConfirm = false }, onConfirmCommit = { showCommitConfirm = false; onCommitCheckpoint() },
        onDismissDelete = { showDeleteConfirm = false }, onConfirmDelete = { showDeleteConfirm = false; onDelete() },
        onDismissResize = { showResizeDialog = false }, onConfirmResize = { newGb -> showResizeDialog = false; onResizeDisk(newGb) },
        onDismissDesktopEnv = { showDesktopEnvSheet = false },
        onProbeDesktops = onProbeDesktops, onSaveDefaultDesktop = onSaveDefaultDesktop,
        onInstallOrSwitchDesktop = onInstallOrSwitchDesktop, onCancelDesktopInstall = onCancelDesktopInstall,
        resolvedDistroId = resolvedDistroId, deviceArch = deviceArch, defaultDistroMirrorId = defaultDistroMirrorId,
        showMirrorSheet = showMirrorSheet, mirrorSpeedState = mirrorSpeedState, onDismissMirror = { showMirrorSheet = false },
        onLoadCachedMirrorSpeeds = onLoadCachedMirrorSpeeds, onRunMirrorSpeedTest = onRunMirrorSpeedTest,
        onCancelMirrorSpeedTest = onCancelMirrorSpeedTest, onSetInstanceMirror = onSetInstanceMirror,
        showSshSheet = showSshSheet, sshState = sshState, usedSshPorts = usedSshPorts, onDismissSsh = { showSshSheet = false },
        onProbeSsh = onProbeSsh, onGenerateSshKeyPair = onGenerateSshKeyPair, onSaveAndApplySsh = onSaveAndApplySsh, onStopSsh = onStopSsh,
    )

    if (showExchangeExportDialog) {
        ExchangeExportPickerDialog(
            files = exchangeFiles, loading = exchangeFilesLoading, error = exchangeFilesError, onRefresh = onListExchangeFiles,
            onSelectFile = { entry -> pendingExportFilename = entry.name; showExchangeExportDialog = false; safExchangeExportPicker.launch(entry.name) },
            onDismiss = { showExchangeExportDialog = false },
        )
    }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val statusText = stringResource(when { frozen -> R.string.status_paused; running -> R.string.status_running; else -> R.string.status_stopped })
    val statusColor = when { frozen -> semantic.statusPaused; running -> semantic.statusRunning; else -> cs.onSurfaceVariant }
    val maintenanceLocked = busy || localeApplying || desktopState.desktopInstallInstanceId == cfg.id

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
                actions = { StatusPill(text = statusText, color = statusColor, modifier = Modifier.padding(end = 12.dp)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            InstanceRuntimeSummaryCard(cfg = cfg, live = live, running = running)
            InstanceNetworkSection(
                cfg = cfg, live = live, hostHasIpv6 = hostHasIpv6, busy = busy,
                onSelectNetworkMode = onSetNetworkMode, onShowMessage = onShowMessage,
            )

            // Card 1 — Everyday Config
            GroupedSettingsCard(title = stringResource(R.string.detail_section_config)) {
                Row(
                    modifier = Modifier.fillMaxWidth().testTag("detail_desktop_env_row")
                        .clickable { showDesktopEnvSheet = true }
                        .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.detail_desktop_row_title), style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
                        Text(UiMessageMapper.desktopProfileName(cfg.desktopProfile).asString(), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                }
                if (resolvedDistroId != null) {
                    SettingsHairlineDivider()
                    DistroMirrorSummaryRow(
                        title = stringResource(R.string.mirror_row_title),
                        summary = formatMirrorSummaryLabel(resolvedDistroId, deviceArch, cfg.packageMirrorId, cfg.customMirrorUrl, defaultDistroMirrorId),
                        enabled = !maintenanceLocked, testTag = "detail_mirror_row", onClick = { showMirrorSheet = true },
                    )
                }
                SettingsHairlineDivider()
                InstanceSshSummaryRow(cfg = cfg, sshState = sshState, enabled = !maintenanceLocked, onClick = { showSshSheet = true })
                SettingsHairlineDivider()
                InstanceLanguageSection(
                    cfg, resolvedDistroId, activeRunning, busy,
                    desktopState.desktopInstallInstanceId == cfg.id || sshState.busy || localeApplying,
                    localeApplying, onSetGuestLocale, onApplyLocalePackages,
                )
                SettingsHairlineDivider()
                Column(modifier = Modifier.padding(AegisSpacing.lg)) {
                    ChoiceChipSection(
                        label = stringResource(R.string.detail_power_profile),
                        options = listOf(
                            "balanced" to stringResource(R.string.detail_power_balanced),
                            "performance" to stringResource(R.string.detail_power_performance),
                            "server" to stringResource(R.string.detail_power_server),
                        ),
                        selectedKey = cfg.powerProfile, enabled = !busy, onSelect = onSetPowerProfile,
                    )
                }
                SettingsHairlineDivider()
                ToggleRow(
                    title = stringResource(R.string.detail_autostart_title),
                    subtitle = stringResource(R.string.detail_autostart_subtitle),
                    checked = cfg.autoStart, enabled = !busy, onCheckedChange = { onToggleAutoStart() },
                )
                SettingsHairlineDivider()
                InstanceClipboardSyncRow(checked = cfg.clipboardSync, enabled = !busy, onCheckedChange = onToggleClipboardSync)
                InstanceUsbSummaryRow(
                    instanceId = cfg.id,
                    devices = usbDevices,
                    visible = activeRunning,
                    enabled = !busy,
                    onClick = onOpenUsbDevices,
                )
            }

            // Card 2 — Collapsible Advanced Hardware & Permissions (collapsed by default)
            InstanceAdvancedRuntimeCard(
                cfg = cfg, driverProfiles = driverProfiles, running = running, busy = busy,
                expanded = advancedExpanded, onToggleExpanded = { advancedExpanded = !advancedExpanded },
                onSetGpuMode = onSetGpuMode, onSetDriverProfile = onSetDriverProfile,
                onSetSudoPolicy = onSetSudoPolicy, onCopySudoToken = onCopySudoToken,
                onRequestOciCtlChange = { wantEnable -> if (wantEnable) showOciCtlConfirm = true else onToggleOciCtl() },
                supportsOfficialTurnip = supportsOfficialTurnip,
                officialTurnipVersion = officialTurnipVersion,
                onOpenGraphicsDrivers = onOpenGraphicsDrivers,
            )

            GroupedSettingsCard(title = stringResource(R.string.detail_section_snapshots)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(if (cfg.hasCheckpoint) R.string.detail_snapshot_active_desc else R.string.detail_snapshot_idle_desc),
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    )
                    if (!cfg.hasCheckpoint) {
                        DetailTonalBtn(
                            text = stringResource(R.string.detail_snapshot_create),
                            onClick = { if (running) showCreateCheckpointConfirm = true else onCreateCheckpoint() },
                            enabled = daemonConnected && !busy,
                            modifier = Modifier.testTag("detail_create_checkpoint_btn"),
                            fontWeight = FontWeight.Medium,
                        )
                    } else {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f).testTag("detail_rollback_btn"),
                                onClick = { showRollbackConfirm = true }, enabled = daemonConnected && !busy,
                                shape = btnShape, border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                            ) { Text(stringResource(R.string.detail_snapshot_rollback), color = cs.error, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            Button(
                                modifier = Modifier.weight(1f).testTag("detail_commit_btn"),
                                onClick = { showCommitConfirm = true }, enabled = daemonConnected && !busy, shape = btnShape,
                            ) { Text(stringResource(R.string.detail_snapshot_commit), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.detail_section_storage)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.detail_storage_exchange_label),
                            style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("detail_storage_exchange_label"),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DetailTonalBtn(stringResource(R.string.linux_menu_send_file), { safExchangePicker.launch(arrayOf("*/*")) }, activeRunning && !busy, Modifier.testTag("detail_send_exchange_btn"))
                            DetailTonalBtn(stringResource(R.string.detail_export_exchange_btn), { showExchangeExportDialog = true; onListExchangeFiles() }, activeRunning && !busy, Modifier.testTag("detail_export_exchange_btn"))
                        }
                    }

                    val expandAllowed = daemonConnected && !busy && !running && hostStorage.hasResize2fs && (!cfg.hasCheckpoint || commitNeedsBaseExpand)
                    val resizeLabel = stringResource(if (cfg.hasCheckpoint && commitNeedsBaseExpand) R.string.disk_detail_expand_base_recovery else R.string.disk_detail_resize_btn)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.detail_storage_disk_label),
                            style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("detail_storage_disk_label"),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DetailTonalBtn(resizeLabel, { showResizeDialog = true }, expandAllowed, Modifier.testTag("detail_resize_btn"))
                            DetailTonalBtn(stringResource(R.string.detail_trim_btn), onTrim, daemonConnected && !busy, Modifier.testTag("detail_trim_btn"))
                            DetailTonalBtn(stringResource(R.string.detail_export_btn), { safExportPicker.launch("${cfg.name}.abox") }, daemonConnected && !busy && !running && !cfg.hasCheckpoint, Modifier.testTag("detail_export_btn"))
                        }
                    }

                    if (!hostStorage.hasResize2fs) Text(stringResource(R.string.disk_detail_resize_unavailable), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (running) {
                        Text(stringResource(R.string.disk_detail_stop_to_expand), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    } else if (cfg.hasCheckpoint && !commitNeedsBaseExpand) {
                        Text(stringResource(R.string.disk_detail_checkpoint_expand_hint), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                    }
                    if (cfg.hasCheckpoint) Text(stringResource(R.string.detail_export_snapshot_hint), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                }
            }

            InstanceDeleteFooterCard(busy = busy, onRequestDelete = { showDeleteConfirm = true })
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun DetailTonalBtn(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
) {
    val cs = MaterialTheme.colorScheme
    FilledTonalButton(
        modifier = modifier, onClick = onClick, enabled = enabled,
        shape = RoundedCornerShape(AegisRadius.control),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = cs.secondaryContainer, contentColor = cs.onSecondaryContainer),
    ) { Text(text, fontWeight = fontWeight) }
}

@Composable
private fun InstanceAdvancedRuntimeCard(
    cfg: InstanceConfig,
    driverProfiles: List<String>,
    running: Boolean,
    busy: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSetGpuMode: (String) -> Unit,
    onSetDriverProfile: (String) -> Unit,
    onSetSudoPolicy: (String) -> Unit,
    onCopySudoToken: () -> Unit,
    onRequestOciCtlChange: (Boolean) -> Unit,
    supportsOfficialTurnip: Boolean,
    officialTurnipVersion: String?,
    onOpenGraphicsDrivers: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val gpuLabel = stringResource(
        when (cfg.gpuMode) {
            "track1_adreno_turnip" -> R.string.detail_gpu_turnip
            "track2_virgl_venus" -> R.string.detail_gpu_virgl
            "track3_software" -> R.string.detail_gpu_software
            else -> R.string.detail_gpu_auto
        },
    )
    val sudoLabel = stringResource(
        when (cfg.sudoPolicy) {
            "require_token" -> R.string.detail_sudo_token
            "disabled" -> R.string.detail_sudo_disabled
            else -> R.string.detail_sudo_passwordless
        },
    )

    GroupedSettingsCard(modifier = Modifier.testTag("detail_advanced_runtime_card")) {
        Row(
            modifier = Modifier.fillMaxWidth().testTag("detail_advanced_runtime_toggle")
                .clickable(onClick = onToggleExpanded)
                .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.detail_section_advanced_runtime),
                    style = MaterialTheme.typography.bodyLarge, color = cs.onSurface,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.detail_advanced_summary_fmt, gpuLabel, sudoLabel),
                    modifier = Modifier.testTag("detail_advanced_runtime_summary"),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, tint = cs.onSurfaceVariant)
        }
        if (expanded) {
            SettingsHairlineDivider()
            Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (running) {
                    Text(
                        stringResource(R.string.detail_stop_to_edit),
                        style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused,
                        modifier = Modifier.testTag("detail_stop_to_edit_notice"),
                    )
                }
                Column(
                    modifier = Modifier.testTag("detail_gpu_mode_section"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ChoiceChipSection(
                        label = stringResource(R.string.detail_gpu_mode),
                        options = listOf(
                            "auto" to stringResource(R.string.detail_gpu_auto),
                            "track1_adreno_turnip" to stringResource(R.string.detail_gpu_turnip),
                            "track2_virgl_venus" to stringResource(R.string.detail_gpu_virgl),
                            "track3_software" to stringResource(R.string.detail_gpu_software),
                        ),
                        selectedKey = cfg.gpuMode, enabled = !running && !busy, onSelect = onSetGpuMode,
                    )
                    val installedTurnipVer = officialTurnipVersion?.takeIf { it.isNotBlank() }
                    val showGetTurnipCta = supportsOfficialTurnip && installedTurnipVer == null &&
                        cfg.driverProfile.isEmpty() &&
                        (cfg.gpuMode == "auto" || cfg.gpuMode == "track1_adreno_turnip")
                    when {
                        cfg.gpuMode == "auto" && cfg.driverProfile.isEmpty() && supportsOfficialTurnip && installedTurnipVer != null -> Text(
                            stringResource(R.string.detail_gpu_hint_auto_turnip, installedTurnipVer),
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("detail_gpu_hint_auto_turnip"),
                        )
                        cfg.gpuMode == "auto" -> Text(
                            stringResource(R.string.detail_gpu_hint_auto),
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("detail_gpu_hint_auto"),
                        )
                        cfg.gpuMode == "track1_adreno_turnip" && cfg.driverProfile.isEmpty() && installedTurnipVer == null -> Text(
                            stringResource(R.string.detail_gpu_hint_turnip_missing),
                            style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused,
                            modifier = Modifier.testTag("detail_gpu_hint_turnip_missing"),
                        )
                    }
                    if (showGetTurnipCta) {
                        TextButton(
                            onClick = onOpenGraphicsDrivers,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("detail_get_turnip_btn"),
                        ) { Text(stringResource(R.string.detail_get_turnip_btn)) }
                    }
                }
                if (driverProfiles.isNotEmpty() || cfg.driverProfile.isNotEmpty()) {
                    val driverChoices = (driverProfiles + listOfNotNull(cfg.driverProfile.takeIf { it.isNotEmpty() })).distinct()
                    Box(Modifier.testTag("detail_driver_profile_section")) {
                        ChoiceChipSection(
                            label = stringResource(R.string.detail_driver_profile),
                            options = listOf("" to stringResource(R.string.detail_driver_default)) + driverChoices.map { it to it },
                            selectedKey = cfg.driverProfile, enabled = !running && !busy, onSelect = onSetDriverProfile,
                        )
                    }
                }
                Box(Modifier.testTag("detail_sudo_policy_section")) {
                    ChoiceChipSection(
                        label = stringResource(R.string.detail_sudo_policy),
                        options = listOf(
                            "passwordless" to stringResource(R.string.detail_sudo_passwordless),
                            "require_token" to stringResource(R.string.detail_sudo_token),
                            "disabled" to stringResource(R.string.detail_sudo_disabled),
                        ),
                        selectedKey = cfg.sudoPolicy, enabled = !running && !busy, onSelect = onSetSudoPolicy,
                    )
                }
                if (cfg.sudoPolicy == "passwordless") {
                    Text(
                        stringResource(R.string.sudo_passwordless_usage_hint),
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                        modifier = Modifier.testTag("detail_sudo_passwordless_hint"),
                    )
                }
                if (cfg.sudoPolicy == "require_token") {
                    Text(
                        stringResource(R.string.sudo_token_usage_hint),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = cs.onSurfaceVariant,
                    )
                    DetailTonalBtn(stringResource(R.string.sudo_copy_export_cmd), onCopySudoToken, true, Modifier.testTag("detail_copy_sudo_token_btn"))
                }
            }
            SettingsHairlineDivider()
            ToggleRow(
                title = stringResource(R.string.detail_oci_cli_title),
                subtitle = stringResource(R.string.detail_oci_cli_subtitle),
                checked = cfg.enableOciCtl, enabled = !running && !busy, onCheckedChange = onRequestOciCtlChange,
                rowTestTag = "detail_oci_ctl_row", switchTestTag = "detail_oci_ctl_toggle",
            )
        }
    }
}
