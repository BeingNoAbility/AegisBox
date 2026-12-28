package com.aegisbox.app.ui.linux

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DesktopWindows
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
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.EmptyStateCard
import com.aegisbox.app.ui.components.MetricChip
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinuxTab(
    state: AegisUiState,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onDeployDistro: (distroId: String, name: String, sizeGb: Int) -> Unit,
    onImportTarball: (uri: Uri, name: String, sizeGb: Int) -> Unit,
    onImportBackup: (uri: Uri) -> Unit,
    onStart: (InstanceConfig) -> Unit,
    onStop: (Int) -> Unit,
    onDesktop: (Int) -> Unit,
    onTerminal: (Int) -> Unit,
    onOpenDetails: (Int) -> Unit,
    onSendSafFile: (Int, Uri) -> Unit,
    onToggleFreeze: (Int, Boolean) -> Unit,
    onDelete: (Int) -> Unit,
) {
    var showCreateSheet by remember { mutableStateOf(false) }
    var pendingTarName by remember { mutableStateOf("custom-linux") }
    var pendingTarSizeGb by remember { mutableIntStateOf(8) }
    var exchangeTargetId by remember { mutableStateOf<Int?>(null) }

    val safTarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportTarball(uri, pendingTarName, pendingTarSizeGb)
    }
    val safBackupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportBackup(uri)
    }
    val safExchangePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = exchangeTargetId
        if (uri != null && id != null) onSendSafFile(id, uri)
    }

    if (showCreateSheet) {
        CreateLinuxHostSheet(
            daemonConnected = state.daemonConnected,
            busy = state.busy,
            onDismiss = { showCreateSheet = false },
            onDeployDistro = { distroId, name, sizeGb ->
                showCreateSheet = false
                onDeployDistro(distroId, name, sizeGb)
            },
            onPickBackup = {
                showCreateSheet = false
                safBackupPicker.launch(arrayOf("*/*"))
            },
            onPickTarball = { name, sizeGb ->
                pendingTarName = name.ifBlank { "custom-linux" }
                pendingTarSizeGb = sizeGb
                showCreateSheet = false
                safTarPicker.launch(arrayOf("*/*"))
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = state.busy && state.daemonConnected,
            onRefresh = { if (state.daemonConnected) onRefresh() else onConnect() },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 84.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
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
                            onToggleFreeze = { frozen -> onToggleFreeze(cfg.id, frozen) },
                            onDelete = { onDelete(cfg.id) },
                        )
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = { showCreateSheet = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("linux_fab_add"),
            containerColor = AegisColors.Emerald,
            contentColor = AegisColors.Bg,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.linux_fab_desc))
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
) {
    val running = live != null && live.state != "Stopped"
    val frozen = live?.state == "Frozen"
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
                    text = "${cfg.distro} · ${cfg.sizeGb} GB",
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cfg.hasCheckpoint) StatusPill(stringResource(R.string.status_snapshot), AegisColors.Amber)
                StatusPill(
                    text = when {
                        frozen -> stringResource(R.string.status_frozen)
                        running -> stringResource(R.string.status_running)
                        else -> stringResource(R.string.status_stopped)
                    },
                    color = when {
                        frozen -> AegisColors.Amber
                        running -> AegisColors.Emerald
                        else -> AegisColors.Muted
                    },
                )
            }
        }

        if (live != null && live.state != "Stopped") {
            val memMb = live.memoryBytes / (1024 * 1024)
            val gpuText = when (live.gpuModeActive) {
                "track1_adreno_turnip" -> stringResource(R.string.detail_gpu_turnip)
                "track2_virgl_venus" -> stringResource(R.string.detail_gpu_virgl)
                else -> stringResource(R.string.detail_gpu_software)
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricChip("RAM", "$memMb MiB", AegisColors.Cyan)
                MetricChip("Tasks", live.taskCount.toString(), AegisColors.Emerald)
                MetricChip("GPU", gpuText, AegisColors.OnSurface)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!running) {
                    Button(
                        onClick = onStart,
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.testTag("linux_card_start_${cfg.id}"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(16.dp))
                        Text(stringResource(R.string.linux_action_start), fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
                    }
                } else {
                    Button(
                        onClick = onDesktop,
                        modifier = Modifier.testTag("linux_card_desktop_${cfg.id}"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) {
                        Icon(Icons.Rounded.DesktopWindows, null, modifier = Modifier.size(15.dp))
                        Text(" " + stringResource(R.string.linux_action_desktop), fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
                    }
                    Button(
                        onClick = onTerminal,
                        modifier = Modifier.testTag("linux_card_terminal_${cfg.id}"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                    ) {
                        Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(15.dp))
                        Text(" " + stringResource(R.string.linux_action_terminal), fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.testTag("linux_card_stop_${cfg.id}"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, null, tint = AegisColors.Red, modifier = Modifier.size(15.dp))
                        Text(" " + stringResource(R.string.linux_action_stop), color = AegisColors.Red, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }

            Box {
                IconButton(onClick = { menuExpanded = true }, modifier = Modifier.testTag("linux_card_more_${cfg.id}")) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.action_more), tint = AegisColors.Muted)
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = AegisColors.SurfaceVariant,
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.linux_menu_details), color = AegisColors.OnSurface) },
                        leadingIcon = { Icon(Icons.Rounded.Settings, null, tint = AegisColors.Cyan) },
                        onClick = { menuExpanded = false; onOpenDetails() },
                    )
                    if (running) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.linux_menu_send_file), color = AegisColors.OnSurface) },
                            leadingIcon = { Icon(Icons.Rounded.FileUpload, null, tint = AegisColors.Emerald) },
                            onClick = { menuExpanded = false; onSendFile() },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (frozen) stringResource(R.string.linux_menu_resume) else stringResource(R.string.linux_menu_freeze),
                                    color = AegisColors.Amber,
                                )
                            },
                            leadingIcon = {
                                Icon(if (frozen) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, null, tint = AegisColors.Amber)
                            },
                            onClick = { menuExpanded = false; onToggleFreeze(frozen) },
                        )
                    }
                    DropdownMenuItem(
                        modifier = Modifier.testTag("linux_card_delete_${cfg.id}"),
                        text = { Text(stringResource(R.string.action_delete), color = AegisColors.Red) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = AegisColors.Red) },
                        enabled = !busy,
                        onClick = { menuExpanded = false; showDeleteConfirm = true },
                    )
                }
            }
        }
    }
}
