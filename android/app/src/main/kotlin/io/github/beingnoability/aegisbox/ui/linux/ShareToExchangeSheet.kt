package io.github.beingnoability.aegisbox.ui.linux

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.IncomingShareParser
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.PendingShareBatch
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

/**
 * Stateless confirmation sheet for delivering inbound Android Share files into a running Linux
 * host's `~/Exchange`. Never auto-delivers; requires an explicit primary CTA tap, and keeps
 * Connect / Start / Resume actions in-place so temporary incoming URI read grants stay alive.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareToExchangeSheet(
    batch: PendingShareBatch,
    instances: List<InstanceConfig>,
    runningInstanceIds: Set<Int>,
    frozenInstanceIds: Set<Int>,
    daemonConnected: Boolean,
    busy: Boolean,
    onSendToInstance: (Int) -> Unit,
    onConnectDaemon: () -> Unit,
    onStartInstance: (Int) -> Unit,
    onResumeInstance: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)

    val activeInstances = remember(instances, runningInstanceIds, frozenInstanceIds) {
        instances.filter { it.id in runningInstanceIds && it.id !in frozenInstanceIds }
    }
    var selectedId by remember { mutableStateOf(activeInstances.firstOrNull()?.id) }
    LaunchedEffect(activeInstances) {
        if (selectedId == null || activeInstances.none { it.id == selectedId }) {
            selectedId = activeInstances.firstOrNull()?.id
        }
    }

    val busyNow by rememberUpdatedState(busy)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target -> target != SheetValue.Hidden || !busyNow },
    )

    val countLabel = if (batch.items.size == 1) {
        stringResource(R.string.share_sheet_file_count_one, batch.items.size)
    } else {
        stringResource(R.string.share_sheet_file_count_other, batch.items.size)
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busyNow) onDismiss() },
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !busyNow),
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleLineTitle(
                    text = stringResource(R.string.share_sheet_title),
                    fontSize = 18.sp,
                    modifier = Modifier.weight(1f).testTag("share_sheet_title"),
                )
                StatusPill(
                    text = countLabel,
                    color = cs.primary,
                    showDot = false,
                    modifier = Modifier.testTag("share_sheet_file_count"),
                )
            }

            if (batch.truncatedCount > 0) {
                ShareWarningBanner(
                    text = stringResource(
                        R.string.share_warning_truncated,
                        IncomingShareParser.MAX_SHARED_FILES,
                        batch.truncatedCount,
                    ),
                    testTag = "share_sheet_warning_truncated",
                )
            }
            if (batch.skippedUnsafeCount > 0) {
                ShareWarningBanner(
                    text = stringResource(R.string.share_warning_skipped_unsafe, batch.skippedUnsafeCount),
                    testTag = "share_sheet_warning_skipped",
                )
            }

            AegisCard(containerColor = cs.surfaceContainer) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 140.dp)
                        .verticalScroll(rememberScrollState())
                        .testTag("share_sheet_file_list"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    batch.items.forEachIndexed { idx, item ->
                        Row(
                            modifier = Modifier.fillMaxWidth().testTag("share_sheet_file_$idx"),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Description,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            item.sizeBytes?.takeIf { it >= 0L }?.let { bytes ->
                                Text(
                                    text = DiskStorageStats.formatFileSize(bytes),
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            when {
                !daemonConnected -> {
                    AegisCard(containerColor = cs.surfaceContainer) {
                        Text(
                            text = stringResource(R.string.share_sheet_connect_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.statusPaused,
                            modifier = Modifier.testTag("share_sheet_connect_hint"),
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth().testTag("share_sheet_connect_btn"),
                            enabled = !busy,
                            shape = btnShape,
                            onClick = onConnectDaemon,
                        ) {
                            Text(
                                text = stringResource(R.string.action_connect),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                instances.isEmpty() -> {
                    AegisCard(containerColor = cs.surfaceContainer) {
                        Text(
                            text = stringResource(R.string.share_sheet_no_hosts),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.testTag("share_sheet_no_hosts"),
                        )
                    }
                }

                activeInstances.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.share_sheet_no_running_hosts),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.statusPaused,
                        modifier = Modifier.testTag("share_sheet_no_running_hosts"),
                    )
                    AegisCard(containerColor = cs.surfaceContainer) {
                        instances.forEach { cfg ->
                            val isFrozen = cfg.id in frozenInstanceIds
                            Row(
                                modifier = Modifier.fillMaxWidth().testTag("share_sheet_inactive_host_${cfg.id}"),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = cfg.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stringResource(if (isFrozen) R.string.status_frozen else R.string.status_stopped),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isFrozen) semantic.statusPaused else cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                FilledTonalButton(
                                    modifier = Modifier.testTag(
                                        if (isFrozen) "share_sheet_resume_${cfg.id}" else "share_sheet_start_${cfg.id}",
                                    ),
                                    enabled = !busy,
                                    shape = btnShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    onClick = { if (isFrozen) onResumeInstance(cfg.id) else onStartInstance(cfg.id) },
                                ) {
                                    Text(
                                        text = stringResource(if (isFrozen) R.string.linux_menu_resume else R.string.linux_action_start),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    Text(
                        text = stringResource(R.string.share_sheet_target_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        activeInstances.forEach { cfg ->
                            val selected = cfg.id == selectedId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(btnShape)
                                    .background(if (selected) cs.primaryContainer.copy(alpha = 0.4f) else cs.surfaceContainer)
                                    .border(
                                        width = if (selected) 1.dp else 0.75.dp,
                                        color = if (selected) cs.primary else cs.outlineVariant,
                                        shape = btnShape,
                                    )
                                    .selectable(
                                        selected = selected,
                                        enabled = !busy,
                                        role = Role.RadioButton,
                                        onClick = { selectedId = cfg.id },
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                                    .testTag("share_sheet_host_${cfg.id}"),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null, enabled = !busy)
                                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = cfg.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = cfg.distro,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                StatusPill(
                                    text = stringResource(R.string.status_running),
                                    color = semantic.statusRunning,
                                )
                            }
                        }
                    }
                }
            }

            val selectedTarget = activeInstances.firstOrNull { it.id == selectedId } ?: activeInstances.firstOrNull()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(if (daemonConnected && selectedTarget != null) 0.75f else 1f)
                        .testTag("share_sheet_cancel_btn"),
                    enabled = !busy,
                    shape = btnShape,
                    onClick = onDismiss,
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (daemonConnected && selectedTarget != null) {
                    Button(
                        modifier = Modifier.weight(1.25f).testTag("share_sheet_send_btn"),
                        enabled = !busy && batch.items.isNotEmpty(),
                        shape = btnShape,
                        onClick = { onSendToInstance(selectedTarget.id) },
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = cs.onPrimary,
                            )
                            Spacer(Modifier.size(8.dp))
                        }
                        Text(
                            text = stringResource(R.string.share_sheet_send_btn, selectedTarget.name),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ShareWarningBanner(text: String, testTag: String) {
    val semantic = AegisTheme.semantic
    val shape = RoundedCornerShape(AegisRadius.control)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(semantic.statusPaused.copy(alpha = 0.12f))
            .border(0.75.dp, semantic.statusPaused.copy(alpha = 0.45f), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(testTag),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = semantic.statusPaused,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = semantic.statusPaused,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun ShareToExchangeSheetHost(
    vm: AegisViewModel,
    state: AegisUiState,
    onConnect: () -> Unit,
) {
    val batch = state.pendingShareBatch ?: return
    val runningIds = remember(state.liveStatuses) {
        state.liveStatuses.values
            .filter { !it.isOci && !it.state.equals("Stopped", ignoreCase = true) }
            .map { it.id }
            .toSet()
    }
    val frozenIds = remember(state.liveStatuses) {
        state.liveStatuses.values
            .filter { !it.isOci && it.state.equals("frozen", ignoreCase = true) }
            .map { it.id }
            .toSet()
    }
    ShareToExchangeSheet(
        batch = batch,
        instances = state.configs,
        runningInstanceIds = runningIds,
        frozenInstanceIds = frozenIds,
        daemonConnected = state.daemonConnected,
        busy = state.busy,
        onSendToInstance = { vm.deliverPendingShareToInstance(it) },
        onConnectDaemon = onConnect,
        onStartInstance = { id -> state.configs.firstOrNull { it.id == id }?.let { vm.startInstance(it) } },
        onResumeInstance = { id -> vm.toggleFreeze(id, isFrozen = true) },
        onDismiss = { vm.dismissPendingShare() },
    )
}
