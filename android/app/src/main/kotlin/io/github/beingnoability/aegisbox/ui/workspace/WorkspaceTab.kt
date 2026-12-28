package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceTab(
    vm: AegisViewModel,
    state: AegisUiState,
    onSelectMode: (Int) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val desktop by vm.desktopState.collectAsStateWithLifecycle()
    val immersiveDesktop = state.workspaceMode == 1 && desktop.desktopFullscreen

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
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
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
        }

        if (state.workspaceMode == 0) {
            TermlibTerminalPane(
                vm = vm,
                state = state,
                modifier = Modifier.weight(1f),
            )
        } else {
            DesktopWorkspaceView(
                vm = vm,
                state = state,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
