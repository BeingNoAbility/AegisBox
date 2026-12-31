package io.github.beingnoability.aegisbox.ui.linux

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.EmptyStateCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinuxTab(
    state: AegisUiState,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onDeployDistro: (
        distroId: String,
        name: String,
        sizeGb: Int,
        desktopProfile: String,
        mirrorId: String,
        customMirrorUrl: String,
        sshEnabled: Boolean,
        guestLocale: String,
    ) -> Unit,
    onImportTarball: (uri: Uri, name: String, sizeGb: Int, desktopProfile: String, guestLocale: String) -> Unit,
    onImportBackup: (uri: Uri) -> Unit,
    onStart: (InstanceConfig) -> Unit,
    onStop: (Int) -> Unit,
    onDesktop: (Int) -> Unit,
    onTerminal: (Int) -> Unit,
    onOpenDetails: (Int) -> Unit,
    onSendSafFile: (Int, Uri) -> Unit,
    onToggleFreeze: (Int, Boolean) -> Unit,
    onDelete: (Int) -> Unit,
    onListExchangeFiles: (Int) -> Unit = {},
    onExportExchangeFile: (Int, String, Uri) -> Unit = { _, _, _ -> },
    mirrorSpeedState: DistroMirrorSpeedUiState = DistroMirrorSpeedUiState(),
    onLoadCachedMirrorSpeeds: (String) -> Unit = {},
    onRunMirrorSpeedTest: (String, String) -> Unit = { _, _ -> },
    onCancelMirrorSpeedTest: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var showCreateSheet by remember { mutableStateOf(false) }
    var pendingTarName by remember { mutableStateOf("custom-linux") }
    var pendingTarSizeGb by remember { mutableIntStateOf(8) }
    var pendingTarDesktopProfile by remember { mutableStateOf(DesktopProfiles.DEFAULT_ID) }
    var pendingTarGuestLocale by remember { mutableStateOf(DistroLocaleScripts.LOCALE_EN) }
    var exchangeTargetId by remember { mutableStateOf<Int?>(null) }
    var exportExchangeHostId by remember { mutableStateOf<Int?>(null) }
    var pendingExportHostId by remember { mutableStateOf<Int?>(null) }
    var pendingExportFilename by remember { mutableStateOf<String?>(null) }
    var userRefreshing by remember { mutableStateOf(false) }

    LaunchedEffect(userRefreshing, state.busy, state.statusEventId) {
        if (userRefreshing && !state.busy) {
            delay(350L)
            userRefreshing = false
        }
    }

    val safTarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportTarball(uri, pendingTarName, pendingTarSizeGb, pendingTarDesktopProfile, pendingTarGuestLocale)
    }
    val safBackupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportBackup(uri)
    }
    val safExchangePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = exchangeTargetId
        if (uri != null && id != null) onSendSafFile(id, uri)
    }
    val safExchangeExportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val id = pendingExportHostId
        val filename = pendingExportFilename
        pendingExportHostId = null
        pendingExportFilename = null
        if (uri != null && id != null && !filename.isNullOrBlank()) {
            onExportExchangeFile(id, filename, uri)
        }
    }

    exportExchangeHostId?.let { hostId ->
        ExchangeExportPickerDialog(
            files = state.exchangeFilesByInstance[hostId].orEmpty(),
            loading = state.exchangeFilesLoadingInstanceId == hostId,
            error = state.exchangeFilesErrorByInstance[hostId],
            onRefresh = { onListExchangeFiles(hostId) },
            onSelectFile = { entry ->
                pendingExportHostId = hostId
                pendingExportFilename = entry.name
                exportExchangeHostId = null
                safExchangeExportPicker.launch(entry.name)
            },
            onDismiss = { exportExchangeHostId = null },
        )
    }

    if (showCreateSheet) {
        CreateLinuxHostSheet(
            daemonConnected = state.daemonConnected,
            busy = state.busy,
            hostStorage = state.hostStorage,
            deviceArch = state.deviceArch,
            defaultDistroMirrorId = state.defaultDistroMirrorId,
            mirrorSpeedState = mirrorSpeedState,
            onLoadCachedMirrorSpeeds = onLoadCachedMirrorSpeeds,
            onRunMirrorSpeedTest = onRunMirrorSpeedTest,
            onCancelMirrorSpeedTest = onCancelMirrorSpeedTest,
            onDismiss = { showCreateSheet = false },
            onDeployDistro = { distroId, name, sizeGb, deProfile, mId, customUrl, ssh, guestLocale ->
                showCreateSheet = false
                onDeployDistro(distroId, name, sizeGb, deProfile, mId, customUrl, ssh, guestLocale)
            },
            onPickBackup = {
                showCreateSheet = false
                safBackupPicker.launch(arrayOf("*/*"))
            },
            onPickTarball = { name, sizeGb, deProfile, guestLocale ->
                pendingTarName = name.ifBlank { "custom-linux" }
                pendingTarSizeGb = sizeGb
                pendingTarDesktopProfile = deProfile
                pendingTarGuestLocale = guestLocale
                showCreateSheet = false
                safTarPicker.launch(arrayOf("*/*"))
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = userRefreshing,
            onRefresh = {
                userRefreshing = true
                if (state.daemonConnected) onRefresh() else onConnect()
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = AegisSpacing.lg, end = AegisSpacing.lg, top = AegisSpacing.md, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(AegisSpacing.md),
            ) {
                if (state.hostStorage.hostLowStorage) {
                    item(key = "linux_low_storage") {
                        AegisCard(containerColor = cs.surfaceContainer) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                StatusDot(color = AegisTheme.semantic.statusPaused, size = 6.dp)
                                Text(
                                    text = stringResource(R.string.disk_guard_low_banner),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (state.configs.isEmpty()) {
                    item(key = "linux_empty") {
                        EmptyStateCard(
                            modifier = Modifier.testTag("linux_empty_state"),
                            icon = Icons.Rounded.Computer,
                            title = stringResource(R.string.linux_empty_title),
                            body = stringResource(R.string.linux_empty_body),
                            ctaLabel = if (state.daemonConnected) stringResource(R.string.linux_empty_cta)
                            else stringResource(R.string.action_connect),
                            onCtaClick = { if (state.daemonConnected) showCreateSheet = true else onConnect() },
                            ctaEnabled = !state.busy,
                        )
                    }
                } else {
                    items(state.configs, key = { it.id }) { cfg ->
                        LinuxInstanceCard(
                            cfg = cfg,
                            live = state.liveStatuses[cfg.id],
                            diskUsage = state.instanceDiskUsage[cfg.id],
                            daemonConnected = state.daemonConnected,
                            busy = state.busy,
                            onStart = { onStart(cfg) },
                            onStop = { onStop(cfg.id) },
                            onDesktop = { onDesktop(cfg.id) },
                            onTerminal = { onTerminal(cfg.id) },
                            onOpenDetails = { onOpenDetails(cfg.id) },
                            onSendFile = {
                                exchangeTargetId = cfg.id
                                safExchangePicker.launch(arrayOf("*/*"))
                            },
                            onExportFile = {
                                exportExchangeHostId = cfg.id
                                onListExchangeFiles(cfg.id)
                            },
                            onToggleFreeze = { frozen -> onToggleFreeze(cfg.id, frozen) },
                            onDelete = { onDelete(cfg.id) },
                        )
                    }
                }
            }
        }

        if (state.configs.isNotEmpty()) {
            FloatingActionButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    showCreateSheet = true
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(AegisSpacing.lg)
                    .testTag("linux_fab_add"),
                containerColor = cs.primary,
                contentColor = cs.onPrimary,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.linux_fab_desc))
            }
        }
    }
}

@Composable
fun LinuxInstanceCard(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onDesktop: () -> Unit,
    onTerminal: () -> Unit,
    onOpenDetails: () -> Unit,
    onSendFile: () -> Unit,
    onToggleFreeze: (Boolean) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    diskUsage: DiskUsageInfo? = null,
    onExportFile: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val haptics = LocalHapticFeedback.current
    val running = live != null && !live.state.equals("Stopped", ignoreCase = true)
    val frozen = live?.state.equals("frozen", ignoreCase = true)
    val activeRunning = running && !frozen
    var menuExpanded by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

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
            testTagPrefix = "delete_linux_${cfg.id}",
        )
    }

    val storageGuardFrozen = live?.storageGuardFrozen == true
    val dotColor = when {
        frozen || storageGuardFrozen -> semantic.statusPaused
        running -> semantic.statusRunning
        else -> cs.onSurfaceVariant
    }
    val checkpointSuffix = if (cfg.hasCheckpoint) " · ${stringResource(R.string.status_snapshot)}" else ""
    val usedTotal = diskUsage?.let { it.allocatedBytes + it.deltaAllocatedBytes }
    val diskSegment = if (usedTotal != null) {
        stringResource(R.string.disk_card_usage_fmt, DiskStorageStats.formatBytes(usedTotal), cfg.sizeGb)
    } else {
        "${cfg.sizeGb} GB"
    }

    AegisCard(
        modifier = modifier.testTag("linux_card_${cfg.id}"),
        onClick = onOpenDetails,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = cfg.name, modifier = Modifier.testTag("linux_card_title_${cfg.id}"))
                Text(
                    text = "${localizedDistroLabel(cfg.distro)} · $diskSegment$checkpointSuffix",
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (frozen) {
                StatusPill(
                    text = stringResource(R.string.linux_card_paused_badge),
                    color = semantic.statusPaused,
                    modifier = Modifier.testTag("linux_card_paused_badge_${cfg.id}"),
                )
            } else {
                StatusDot(color = dotColor, hollow = !running, size = 7.dp)
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(36.dp).testTag("linux_card_more_${cfg.id}"),
                ) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = cs.onSurfaceVariant)
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = cs.surfaceContainerHigh,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.linux_menu_details), color = cs.onSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Settings, null, tint = cs.onSurfaceVariant) },
                        onClick = { menuExpanded = false; onOpenDetails() },
                    )
                    if (activeRunning) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.linux_menu_send_file), color = cs.onSurface) },
                            leadingIcon = { Icon(Icons.Rounded.FileUpload, null, tint = cs.onSurfaceVariant) },
                            onClick = { menuExpanded = false; onSendFile() },
                        )
                        DropdownMenuItem(
                            modifier = Modifier.testTag("linux_card_export_file_${cfg.id}"),
                            text = { Text(stringResource(R.string.detail_export_exchange_btn), color = cs.onSurface) },
                            leadingIcon = { Icon(Icons.Rounded.FileDownload, null, tint = cs.onSurfaceVariant) },
                            onClick = { menuExpanded = false; onExportFile() },
                        )
                    }
                    if (running) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (frozen) stringResource(R.string.linux_menu_resume) else stringResource(R.string.linux_menu_freeze),
                                    color = cs.onSurface,
                                )
                            },
                            leadingIcon = {
                                Icon(if (frozen) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, null, tint = cs.onSurfaceVariant)
                            },
                            onClick = { menuExpanded = false; onToggleFreeze(frozen) },
                        )
                    }
                    DropdownMenuItem(
                        modifier = Modifier.testTag("linux_card_delete_${cfg.id}"),
                        text = { Text(stringResource(R.string.action_delete), color = cs.error) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = cs.error) },
                        enabled = !busy,
                        onClick = { menuExpanded = false; showDeleteConfirm = true },
                    )
                }
            }
        }

        if (storageGuardFrozen) {
            Text(
                text = stringResource(R.string.disk_guard_paused_badge),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.statusPaused,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (live != null && running) {
            val memMb = live.memoryBytes / (1024 * 1024)
            val gpuText = when (live.gpuModeActive) {
                "track1_adreno_turnip" -> stringResource(R.string.detail_gpu_turnip)
                "track2_virgl_venus" -> stringResource(R.string.detail_gpu_virgl)
                else -> stringResource(R.string.detail_gpu_software)
            }
            val tasksText = stringResource(
                if (live.taskCount == 1) R.string.host_tasks_one else R.string.host_tasks_other,
                live.taskCount,
            )
            Text(
                text = "$memMb MiB · $tasksText · $gpuText",
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val btnShape = RoundedCornerShape(AegisRadius.control)
        val tonalColors = ButtonDefaults.filledTonalButtonColors(
            containerColor = cs.secondaryContainer,
            contentColor = cs.onSecondaryContainer,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                    modifier = Modifier.testTag("linux_card_start_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            } else if (frozen) {
                Button(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleFreeze(true)
                    },
                    enabled = daemonConnected && !busy,
                    shape = btnShape,
                    modifier = Modifier.testTag("linux_card_resume_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_resume), fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                FilledTonalButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStop()
                    },
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("linux_card_stop_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.linux_action_stop), fontWeight = FontWeight.Medium, maxLines = 1)
                }
            } else {
                Button(
                    onClick = onDesktop,
                    shape = btnShape,
                    modifier = Modifier.testTag("linux_card_desktop_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.DesktopWindows, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(R.string.linux_action_desktop), fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                FilledTonalButton(
                    onClick = onTerminal,
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("linux_card_terminal_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(R.string.linux_action_terminal), fontWeight = FontWeight.Medium, maxLines = 1)
                }
                FilledTonalButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStop()
                    },
                    shape = btnShape,
                    colors = tonalColors,
                    modifier = Modifier.testTag("linux_card_stop_${cfg.id}"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.linux_action_stop), fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
    }
}
