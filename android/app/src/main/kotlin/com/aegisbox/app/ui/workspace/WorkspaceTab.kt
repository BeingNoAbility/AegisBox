package com.aegisbox.app.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.AegisViewModel
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceTab(
    vm: AegisViewModel,
    state: AegisUiState,
    onSelectMode: (Int) -> Unit,
    onAttachTerminal: (Int) -> Unit,
    onSendTerminal: (String) -> Unit,
    onClearTerminal: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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
                ) {
                    Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (state.workspaceMode == 0) {
            TerminalWorkspaceView(
                state = state,
                onAttachSession = onAttachTerminal,
                onSend = onSendTerminal,
                onClear = onClearTerminal,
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

@Composable
private fun TerminalWorkspaceView(
    state: AegisUiState,
    onAttachSession: (Int) -> Unit,
    onSend: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var input by remember { mutableStateOf("") }
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    val runningSessions = remember(state.liveStatuses, state.configs, state.ociContainers) {
        val linuxNames = state.configs.associate { it.id to it.name }
        val ociNames = state.ociContainers.associate { it.id to it.name }
        state.liveStatuses.values
            .filter { it.state == "Running" }
            .sortedBy { it.id }
            .map { st -> st.id to (linuxNames[st.id] ?: ociNames[st.id] ?: st.name) }
    }

    LaunchedEffect(state.terminalLog.length) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    fun sendWithModifiers(payload: String) {
        if (payload.isEmpty()) return
        val effective = when {
            ctrlSticky && payload.length == 1 -> {
                val ch = payload[0].uppercaseChar()
                ctrlSticky = false
                if (ch in 'A'..'Z') (ch.code - 'A'.code + 1).toChar().toString() else payload
            }
            altSticky -> {
                altSticky = false
                "\u001B$payload"
            }
            else -> payload
        }
        onSend(effective)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (runningSessions.isEmpty()) {
                    Text(
                        stringResource(R.string.workspace_no_sessions),
                        color = AegisColors.Muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    runningSessions.forEach { (id, label) ->
                        FilterChip(
                            selected = state.activePtyInstanceId == id,
                            onClick = { onAttachSession(id) },
                            leadingIcon = { Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(14.dp)) },
                            label = { Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = onClear,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text(stringResource(R.string.workspace_clear), fontSize = 11.sp, color = AegisColors.Muted) }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(AegisColors.TerminalBg, RoundedCornerShape(10.dp))
                .border(1.dp, AegisColors.Border, RoundedCornerShape(10.dp))
                .padding(10.dp)
                .verticalScroll(scroll),
        ) {
            Text(
                text = state.terminalLog,
                color = Color(0xFFD1FAE5),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            val attached = state.activePtyInstanceId != null
            ExtraKeyButton("ESC", enabled = attached) { sendWithModifiers("\u001B") }
            ExtraKeyButton("TAB", enabled = attached) { sendWithModifiers("\t") }
            ExtraKeyButton("CTRL", active = ctrlSticky, enabled = attached) { ctrlSticky = !ctrlSticky }
            ExtraKeyButton("ALT", active = altSticky, enabled = attached) { altSticky = !altSticky }
            ExtraKeyButton("↑", enabled = attached) { sendWithModifiers("\u001B[A") }
            ExtraKeyButton("↓", enabled = attached) { sendWithModifiers("\u001B[B") }
            ExtraKeyButton("←", enabled = attached) { sendWithModifiers("\u001B[D") }
            ExtraKeyButton("→", enabled = attached) { sendWithModifiers("\u001B[C") }
            ExtraKeyButton("/", enabled = attached) { sendWithModifiers("/") }
            ExtraKeyButton("-", enabled = attached) { sendWithModifiers("-") }
            ExtraKeyButton("|", enabled = attached) { sendWithModifiers("|") }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = {
                    Text(stringResource(R.string.workspace_cmd_placeholder), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                },
                colors = aegisTextFieldColors(),
            )
            Button(
                onClick = {
                    if (ctrlSticky && input.length == 1) sendWithModifiers(input)
                    else if (altSticky && input.isNotEmpty()) sendWithModifiers(input)
                    else onSend(input + "\n")
                    input = ""
                },
                enabled = state.activePtyInstanceId != null,
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = stringResource(R.string.workspace_send), modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun ExtraKeyButton(
    label: String,
    active: Boolean = false,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
        colors = if (active) {
            ButtonDefaults.outlinedButtonColors(containerColor = AegisColors.Cyan.copy(alpha = 0.22f))
        } else {
            ButtonDefaults.outlinedButtonColors()
        },
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) AegisColors.Cyan else AegisColors.OnSurface,
        )
    }
}
