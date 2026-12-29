package io.github.beingnoability.aegisbox.ui.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import kotlinx.coroutines.flow.onSubscription
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory

/** Calm low-glare studio precision ANSI-16 palette calibrated for `#101215` matte graphite canvas. */
internal val AEGIS_ANSI_16_PALETTE = intArrayOf(
    0xFF1B1F26.toInt(), // 0 Black
    0xFFC96862.toInt(), // 1 Red
    0xFF63A683.toInt(), // 2 Green
    0xFFC89B52.toInt(), // 3 Yellow
    0xFF6F95C4.toInt(), // 4 Blue
    0xFF9E82B8.toInt(), // 5 Magenta
    0xFF629EA4.toInt(), // 6 Cyan
    0xFFCFD5DE.toInt(), // 7 White
    0xFF5C6573.toInt(), // 8 Bright Black
    0xFFDC7D76.toInt(), // 9 Bright Red
    0xFF78BE98.toInt(), // 10 Bright Green
    0xFFDAAE66.toInt(), // 11 Bright Yellow
    0xFF86ACE0.toInt(), // 12 Bright Blue
    0xFFB69BD0.toInt(), // 13 Bright Magenta
    0xFF79B6BC.toInt(), // 14 Bright Cyan
    0xFFF2F4F7.toInt(), // 15 Bright White
)

internal const val STUDIO_TERM_FG_ARGB = 0xFFE5E7EB.toInt()
internal const val STUDIO_TERM_BG_ARGB = 0xFF101215.toInt()
private const val MIN_TERM_FONT_SP = 10
private const val MAX_TERM_FONT_SP = 22

@Composable
internal fun TermlibTerminalPane(
    vm: AegisViewModel,
    state: AegisUiState,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val openSessions by vm.terminalSessions.collectAsStateWithLifecycle()
    val activeId = state.activePtyInstanceId
    var fontSizeSp by rememberSaveable { mutableIntStateOf(13) }
    var showSoftKeyboard by remember { mutableStateOf(false) }
    var modifiers by remember { mutableStateOf(TerminalModifierState()) }
    var lastCols by remember(activeId) { mutableIntStateOf(80) }
    var lastRows by remember(activeId) { mutableIntStateOf(24) }
    val focusRequester = remember { FocusRequester() }
    val modifiersRef = remember { mutableStateOf(modifiers) }
    modifiersRef.value = modifiers

    val sessionTargets = remember(state.liveStatuses, state.configs, state.ociContainers, openSessions) {
        val linuxNames = state.configs.associate { it.id to it.name }
        val ociNames = state.ociContainers.associate { it.id to it.name }
        val runningIds = state.liveStatuses.values.filter { it.state == "Running" }.map { it.id }
        (runningIds + openSessions).distinct().sorted().map { id ->
            val name = linuxNames[id] ?: ociNames[id] ?: state.liveStatuses[id]?.name ?: "#$id"
            id to name
        }
    }

    val emulatorHolder = remember(activeId) {
        if (activeId == null) {
            null
        } else {
            runCatching {
                TerminalEmulatorFactory.create(
                    initialRows = lastRows,
                    initialCols = lastCols,
                    defaultForeground = semantic.terminalInk,
                    defaultBackground = semantic.terminalCanvas,
                    onKeyboardInput = { rawBytes ->
                        val encoded = TerminalKeyEncoder.encodeInputBytes(rawBytes, modifiersRef.value)
                        modifiers = encoded.nextModifiers
                        modifiersRef.value = encoded.nextModifiers
                        vm.sendRawTerminalBytes(encoded.bytes, activeId)
                    },
                    onResize = { dims ->
                        lastCols = dims.columns
                        lastRows = dims.rows
                        vm.resizeTerminal(activeId, dims.columns, dims.rows)
                    },
                    onClipboardCopy = { text ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("AegisBox Terminal", text))
                    },
                    autoDetectUrls = true,
                    boldAsBright = true,
                    maxScrollbackLines = 4000,
                ).also { emu ->
                    emu.applyColorScheme(AEGIS_ANSI_16_PALETTE, STUDIO_TERM_FG_ARGB, STUDIO_TERM_BG_ARGB)
                }
            }
        }
    }

    val emulator: TerminalEmulator? = emulatorHolder?.getOrNull()
    var jvmFallbackText by remember(activeId) { mutableStateOf("") }

    DisposableEffect(emulator) {
        onDispose { runCatching { emulator?.close() } }
    }

    LaunchedEffect(activeId, emulator) {
        if (activeId == null) return@LaunchedEffect
        fun feed(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            if (emulator != null) {
                emulator.writeInput(bytes, 0, bytes.size)
            } else {
                val combined = jvmFallbackText + String(bytes, Charsets.UTF_8)
                jvmFallbackText = if (combined.length > 16000) combined.takeLast(12000) else combined
            }
        }
        var maxReplayedSeq = 0L
        vm.terminalChunks
            .onSubscription {
                val (replayedSeq, snap) = vm.replayTerminalSnapshotWithSeq(activeId)
                maxReplayedSeq = replayedSeq
                if (snap.isNotEmpty()) feed(snap)
            }
            .collect { chunk ->
                if (chunk.instanceId == activeId && chunk.seq > maxReplayedSeq) {
                    feed(chunk.bytes)
                }
            }
    }

    fun sendExtraKey(key: TerminalExtraKey) {
        val targetId = activeId ?: return
        val encoded = TerminalKeyEncoder.encodeExtraKey(key, modifiers)
        modifiers = encoded.nextModifiers
        modifiersRef.value = encoded.nextModifiers
        vm.sendRawTerminalBytes(encoded.bytes, targetId)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Multi-session tabs & monochrome terminal controls (primary reserved for active session only)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sessionTargets.isEmpty()) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = stringResource(R.string.terminal_no_session_short),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    sessionTargets.forEach { (id, label) ->
                        val selected = activeId == id
                        FilterChip(
                            modifier = Modifier.testTag("pty_tab_$id"),
                            selected = selected,
                            onClick = { vm.attachTerminal(id, lastCols, lastRows) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = cs.surfaceContainerLow,
                                labelColor = cs.onSurface,
                                iconColor = cs.onSurfaceVariant,
                                selectedContainerColor = cs.primary,
                                selectedLabelColor = cs.onPrimary,
                                selectedLeadingIconColor = cs.onPrimary,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = cs.outlineVariant,
                                selectedBorderColor = cs.primary,
                                borderWidth = 0.75.dp,
                            ),
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = { fontSizeSp = (fontSizeSp - 1).coerceAtLeast(MIN_TERM_FONT_SP) },
                enabled = fontSizeSp > MIN_TERM_FONT_SP,
                border = BorderStroke(0.75.dp, cs.outlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
            ) { Text("A-", fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
            OutlinedButton(
                onClick = { fontSizeSp = (fontSizeSp + 1).coerceAtMost(MAX_TERM_FONT_SP) },
                enabled = fontSizeSp < MAX_TERM_FONT_SP,
                border = BorderStroke(0.75.dp, cs.outlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
            ) { Text("A+", fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
            Spacer(Modifier.width(6.dp))
            IconButton(
                onClick = {
                    showSoftKeyboard = !showSoftKeyboard
                    if (showSoftKeyboard) runCatching { focusRequester.requestFocus() }
                },
                enabled = activeId != null,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Rounded.Keyboard,
                    contentDescription = stringResource(R.string.workspace_keyboard),
                    tint = if (showSoftKeyboard) cs.onSurface else cs.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (activeId != null) {
                IconButton(
                    onClick = { vm.attachTerminal(activeId, lastCols, lastRows, forceReconnect = true) },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, stringResource(R.string.action_reconnect), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = { vm.closePty(activeId) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.workspace_close_session), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Real VT100/xterm Canvas (or graceful JVM fallback during host Robolectric tests)
        val terminalShape = RoundedCornerShape(12.dp)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(terminalShape)
                .background(semantic.terminalCanvas, terminalShape)
                .border(0.75.dp, semantic.terminalBorder, terminalShape)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            when {
                activeId == null -> {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val emptyHintRes = if (sessionTargets.isNotEmpty()) {
                            R.string.terminal_select_running_host_hint
                        } else {
                            R.string.workspace_no_sessions
                        }
                        Text(
                            text = stringResource(emptyHintRes),
                            color = semantic.terminalInk.copy(alpha = 0.68f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                emulator != null -> {
                    key(activeId, fontSizeSp) {
                        Terminal(
                            terminalEmulator = emulator,
                            modifier = Modifier.fillMaxSize().testTag("termlib_canvas"),
                            typeface = Typeface.MONOSPACE,
                            initialFontSize = fontSizeSp.sp,
                            minFontSize = MIN_TERM_FONT_SP.sp,
                            maxFontSize = MAX_TERM_FONT_SP.sp,
                            backgroundColor = semantic.terminalCanvas,
                            foregroundColor = semantic.terminalInk,
                            selectionBackgroundColor = cs.primary.copy(alpha = 0.30f),
                            selectionForegroundColor = semantic.terminalInk,
                            keyboardEnabled = true,
                            showSoftKeyboard = showSoftKeyboard,
                            focusRequester = focusRequester,
                            onTerminalTap = {
                                showSoftKeyboard = true
                                runCatching { focusRequester.requestFocus() }
                            },
                            onImeVisibilityChanged = { visible -> showSoftKeyboard = visible },
                            onPasteRequest = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                if (!clip.isNullOrEmpty()) emulator.pasteText(clip)
                            },
                        )
                    }
                }
                else -> {
                    val scroll = rememberScrollState()
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("termlib_jvm_fallback")
                            .padding(8.dp)
                            .verticalScroll(scroll),
                    ) {
                        Text(
                            text = jvmFallbackText.ifBlank { stringResource(R.string.workspace_terminal_session_active, activeId) },
                            color = semantic.terminalInk,
                            fontFamily = FontFamily.Monospace,
                            fontSize = fontSizeSp.sp,
                        )
                    }
                }
            }
        }

        // Mobile extra-keys bar: strictly monochrome neutral except sticky CTRL / ALT in primary
        val attached = activeId != null
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("terminal_extra_keys_bar")
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            ExtraKeyChip("ESC", enabled = attached) { sendExtraKey(TerminalExtraKey.ESC) }
            ExtraKeyChip("TAB", enabled = attached) { sendExtraKey(TerminalExtraKey.TAB) }
            ExtraKeyChip("CTRL", active = modifiers.ctrl, enabled = attached) { modifiers = modifiers.toggleCtrl() }
            ExtraKeyChip("ALT", active = modifiers.alt, enabled = attached) { modifiers = modifiers.toggleAlt() }
            listOf(
                TerminalExtraKey.UP, TerminalExtraKey.DOWN, TerminalExtraKey.LEFT, TerminalExtraKey.RIGHT,
                TerminalExtraKey.HOME, TerminalExtraKey.END, TerminalExtraKey.PGUP, TerminalExtraKey.PGDN,
                TerminalExtraKey.SLASH, TerminalExtraKey.MINUS, TerminalExtraKey.PIPE, TerminalExtraKey.TILDE,
            ).forEach { key ->
                ExtraKeyChip(key.label, enabled = attached) { sendExtraKey(key) }
            }
        }
    }
}

@Composable
private fun ExtraKeyChip(
    label: String,
    active: Boolean = false,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        border = BorderStroke(0.75.dp, if (active) cs.primary else cs.outlineVariant),
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) cs.primary else cs.surfaceContainerLow,
            contentColor = if (active) cs.onPrimary else cs.onSurface,
            disabledContainerColor = cs.surfaceContainerLow.copy(alpha = 0.78f),
            disabledContentColor = cs.onSurface.copy(alpha = 0.58f),
        ),
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
        )
    }
}
