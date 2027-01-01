package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel

/**
 * Returns the single actively running (non-Stopped, non-Frozen) non-OCI Linux host ID,
 * or `null` when zero or multiple Linux hosts are running.
 */
internal fun resolveSingleRunningLinuxHostId(
    liveStatuses: Map<Int, LiveInstanceStatus>,
    configs: List<InstanceConfig> = emptyList(),
): Int? {
    val configIds = configs.mapTo(HashSet()) { it.id }
    val runningLinux = liveStatuses.values.filter { live ->
        val isLinuxHost = !live.isOci && (live.id < 100 || live.id in configIds)
        val isRunning = !live.state.equals("Stopped", ignoreCase = true) &&
            !live.state.equals("Frozen", ignoreCase = true)
        isLinuxHost && isRunning
    }
    return runningLinux.singleOrNull()?.id
}

@Composable
internal fun SingleRunningTerminalAutoAttachEffect(
    daemonConnected: Boolean,
    workspaceMode: Int,
    activePtyInstanceId: Int?,
    singleRunningLinuxId: Int?,
    onAutoAttach: (Int) -> Unit,
) {
    var autoAttachConsumedInVisit by remember { mutableStateOf(false) }

    LaunchedEffect(workspaceMode) {
        if (workspaceMode != 0) {
            autoAttachConsumedInVisit = false
        }
    }

    LaunchedEffect(daemonConnected, workspaceMode, activePtyInstanceId, singleRunningLinuxId) {
        if (workspaceMode != 0) return@LaunchedEffect
        if (activePtyInstanceId != null) {
            // Do not immediately re-attach if the user manually closes this session in the same visit.
            autoAttachConsumedInVisit = true
            return@LaunchedEffect
        }
        if (daemonConnected && singleRunningLinuxId != null && !autoAttachConsumedInVisit) {
            autoAttachConsumedInVisit = true
            onAutoAttach(singleRunningLinuxId)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceTab(
    vm: AegisViewModel,
    state: AegisUiState,
    onSelectMode: (Int) -> Unit,
    onOpenExtraKeyEditor: (String) -> Unit = {},
    onOpenDesktopDisplaySettings: () -> Unit = {},
    onOpenUsbDevices: (Int) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val immersiveDesktop = state.workspaceMode == 1 && desktop.desktopFullscreen
    val showHiddenHudHeaderBtn = state.workspaceMode == 1 &&
        DesktopHudStyle.fromId(state.desktopHudStyle) == DesktopHudStyle.HIDDEN
    var desktopHudOpen by remember { mutableStateOf(false) }

    LaunchedEffect(state.workspaceMode) {
        if (state.workspaceMode != 1) desktopHudOpen = false
    }

    val singleRunningLinuxId = remember(state.liveStatuses, state.configs) {
        resolveSingleRunningLinuxHostId(state.liveStatuses, state.configs)
    }

    SingleRunningTerminalAutoAttachEffect(
        daemonConnected = state.daemonConnected,
        workspaceMode = state.workspaceMode,
        activePtyInstanceId = state.activePtyInstanceId,
        singleRunningLinuxId = singleRunningLinuxId,
        onAutoAttach = { vm.attachTerminal(it) },
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .let { if (state.workspaceMode == 0) it.imePadding() else it }
            .padding(
                horizontal = if (immersiveDesktop) 0.dp else 10.dp,
                vertical = if (immersiveDesktop) 0.dp else 8.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(if (immersiveDesktop) 0.dp else 8.dp),
    ) {
        if (!immersiveDesktop) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .weight(1f)
                        .testTag("workspace_mode_row"),
                ) {
                    val modes = listOf(
                        stringResource(R.string.workspace_terminal),
                        stringResource(R.string.workspace_desktop),
                    )
                    modes.forEachIndexed { idx, label ->
                        SegmentedButton(
                            modifier = Modifier.testTag("workspace_mode_$idx"),
                            selected = state.workspaceMode == idx,
                            onClick = { onSelectMode(idx) },
                            shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                            colors = SegmentedButtonDefaults.colors(
                                activeContainerColor = cs.secondaryContainer,
                                activeContentColor = cs.onSecondaryContainer,
                                inactiveContainerColor = cs.surfaceContainerLow,
                                inactiveContentColor = cs.onSurfaceVariant,
                                activeBorderColor = cs.outlineVariant,
                                inactiveBorderColor = cs.outlineVariant,
                            ),
                        ) {
                            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (showHiddenHudHeaderBtn) {
                    IconButton(
                        onClick = { desktopHudOpen = !desktopHudOpen },
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("workspace_desktop_hud_header_btn"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = stringResource(R.string.desktop_hud_open_controls_cd),
                            tint = if (desktopHudOpen) cs.primary else cs.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        if (state.workspaceMode == 0) {
            TermlibTerminalPane(
                vm = vm,
                state = state,
                modifier = Modifier.weight(1f),
                onOpenExtraKeyEditor = onOpenExtraKeyEditor,
                onOpenUsbDevices = onOpenUsbDevices,
            )
        } else {
            DesktopWorkspaceView(
                vm = vm,
                state = state,
                modifier = Modifier.weight(1f),
                onOpenExtraKeyEditor = onOpenExtraKeyEditor,
                hudMenuExpanded = desktopHudOpen,
                onHudMenuExpandedChange = { desktopHudOpen = it },
                onOpenDesktopDisplaySettings = onOpenDesktopDisplaySettings,
                onOpenUsbDevices = onOpenUsbDevices,
            )
        }
    }
}
