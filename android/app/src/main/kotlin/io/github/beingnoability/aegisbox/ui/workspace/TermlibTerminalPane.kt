package io.github.beingnoability.aegisbox.ui.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import kotlinx.coroutines.flow.onSubscription
import org.connectbot.terminal.SelectionController
import org.connectbot.terminal.SelectionMode
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory

/** Calm low-glare studio precision ANSI-16 palette calibrated for `#101215` matte graphite canvas. */
internal val AEGIS_ANSI_16_PALETTE = intArrayOf(
    0xFF1B1F26.toInt(), 0xFFC96862.toInt(), 0xFF63A683.toInt(), 0xFFC89B52.toInt(), // 0-3 Black..Yellow
    0xFF6F95C4.toInt(), 0xFF9E82B8.toInt(), 0xFF629EA4.toInt(), 0xFFCFD5DE.toInt(), // 4-7 Blue..White
    0xFF5C6573.toInt(), 0xFFDC7D76.toInt(), 0xFF78BE98.toInt(), 0xFFDAAE66.toInt(), // 8-11 Bright Black..Yellow
    0xFF86ACE0.toInt(), 0xFFB69BD0.toInt(), 0xFF79B6BC.toInt(), 0xFFF2F4F7.toInt(), // 12-15 Bright Blue..White
)

internal const val STUDIO_TERM_FG_ARGB = 0xFFE5E7EB.toInt()
internal const val STUDIO_TERM_BG_ARGB = 0xFF101215.toInt()
internal const val MIN_TERM_FONT_SP = 10
internal const val MAX_TERM_FONT_SP = 22

internal enum class TerminalImeAction { NONE, FOCUS_ONLY, FOCUS_AND_SHOW, HIDE }

internal data class TerminalImeTransition(val imeAllowed: Boolean, val action: TerminalImeAction)

/**
 * Pure state-transition rules strictly decoupling observed IME visibility (`imeVisible`)
 * from command/intent state (`imeAllowed`) without timers (preserving floating keyboards).
 */
internal object TerminalImePolicy {
    fun onTerminalTap(imeVisible: Boolean): TerminalImeTransition =
        TerminalImeTransition(true, if (imeVisible) TerminalImeAction.FOCUS_ONLY else TerminalImeAction.FOCUS_AND_SHOW)

    fun onToggleIme(imeVisible: Boolean): TerminalImeTransition =
        if (imeVisible) TerminalImeTransition(false, TerminalImeAction.HIDE)
        else TerminalImeTransition(true, TerminalImeAction.FOCUS_AND_SHOW)

    /** Sync command intent to observed visibility before `key(activeId, fontSizeSp)` rebuilds. */
    fun syncForRebuild(imeVisible: Boolean): Boolean = imeVisible
}

internal class TerminalImeController(
    initialImeAllowed: Boolean = false,
    initialImeVisible: Boolean = false,
    private val onRequestFocus: () -> Unit = {},
    private val onShowKeyboard: () -> Unit = {},
    private val onHideKeyboard: () -> Unit = {},
) {
    var imeAllowed: Boolean = initialImeAllowed
        private set
    var imeVisible: Boolean = initialImeVisible
        private set

    fun onImeVisibilityChanged(visible: Boolean) { imeVisible = visible }
    fun onTerminalTap() = apply(TerminalImePolicy.onTerminalTap(imeVisible))
    fun onToggleIme() = apply(TerminalImePolicy.onToggleIme(imeVisible))
    fun syncForRebuild() { imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible) }
    fun onDisposed() { imeVisible = false }

    private fun apply(transition: TerminalImeTransition) {
        imeAllowed = transition.imeAllowed
        when (transition.action) {
            TerminalImeAction.NONE -> Unit
            TerminalImeAction.FOCUS_ONLY -> onRequestFocus()
            TerminalImeAction.FOCUS_AND_SHOW -> { onRequestFocus(); onShowKeyboard() }
            TerminalImeAction.HIDE -> onHideKeyboard()
        }
    }
}

/**
 * Returns `true` when [event] is an Enter key-down during an active selection so we can clear
 * stale selection BEFORE `termlib`'s `KeyboardHandler` swallows Enter via `finishSelection()`.
 */
internal fun shouldClearSelectionOnKeyIntercept(selectionActive: Boolean, event: KeyEvent): Boolean =
    selectionActive && event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)

internal fun interceptTerminalKey(selectionController: SelectionController?, event: KeyEvent): Boolean {
    val sc = selectionController
    if (sc != null && shouldClearSelectionOnKeyIntercept(sc.isSelectionActive, event)) sc.clearSelection()
    return false
}

/**
 * Upgrades initial single-char long-press selection to full-word mode, re-applies after
 * `termlib`'s finger-up `SelectionReleaseFilter` rollback, and switches back to `CHARACTER`
 * mode so subsequent teardrop handle drags retain full character-level precision.
 */
@Composable
internal fun AutoWordSelectionEffect(
    isSelecting: Boolean,
    isPointerDown: Boolean,
    releaseSeq: Int,
    selectionController: SelectionController?,
    activeId: Int?,
    fontSizeSp: Int,
) {
    var wasSelecting by remember(activeId, fontSizeSp) { mutableStateOf(false) }
    var pendingReleaseReapply by remember(activeId, fontSizeSp) { mutableStateOf(false) }
    LaunchedEffect(isSelecting, selectionController) {
        if (isSelecting && !wasSelecting) {
            runCatching { selectionController?.setSelectionMode(SelectionMode.WORD) }
            if (isPointerDown) {
                pendingReleaseReapply = true
            } else {
                // Pointer already lifted (or non-touch selection): switch back to CHARACTER
                // immediately while preserving the expanded full-word range.
                runCatching { selectionController?.setSelectionMode(SelectionMode.CHARACTER) }
                pendingReleaseReapply = false
            }
        } else if (!isSelecting) {
            pendingReleaseReapply = false
        }
        wasSelecting = isSelecting
    }
    LaunchedEffect(releaseSeq) {
        if (releaseSeq > 0 && pendingReleaseReapply && isSelecting) {
            pendingReleaseReapply = false
            runCatching {
                selectionController?.setSelectionMode(SelectionMode.WORD)
                selectionController?.setSelectionMode(SelectionMode.CHARACTER)
            }
        }
    }
}

@Composable
internal fun TermlibTerminalPane(
    vm: AegisViewModel,
    state: AegisUiState,
    modifier: Modifier = Modifier,
    onOpenExtraKeyEditor: (String) -> Unit = {},
    onOpenUsbDevices: (Int) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val openSessions by vm.terminalSessions.collectAsStateWithLifecycle()
    val usbState by vm.usbState.collectAsStateWithLifecycle()
    val activeId = state.activePtyInstanceId
    val isDesktopHostRunning = activeId != null &&
        state.configs.any { it.id == activeId } &&
        state.liveStatuses[activeId]?.state.equals("Running", ignoreCase = true)
    val fontSizeSp = state.terminalFontSizeSp.coerceIn(MIN_TERM_FONT_SP, MAX_TERM_FONT_SP)
    var imeVisible by remember { mutableStateOf(false) }
    var imeAllowed by remember { mutableStateOf(false) }
    var selectionController by remember(activeId, fontSizeSp) { mutableStateOf<SelectionController?>(null) }
    var isTerminalPointerDown by remember(activeId, fontSizeSp) { mutableStateOf(false) }
    var terminalPointerReleaseSeq by remember(activeId, fontSizeSp) { mutableIntStateOf(0) }
    val isSelecting = selectionController?.isSelectionActive == true
    AutoWordSelectionEffect(
        isSelecting = isSelecting,
        isPointerDown = isTerminalPointerDown,
        releaseSeq = terminalPointerReleaseSeq,
        selectionController = selectionController,
        activeId = activeId,
        fontSizeSp = fontSizeSp,
    )
    var modifiers by remember { mutableStateOf(ExtraKeyModifiers()) }
    var lastCols by remember(activeId) { mutableIntStateOf(80) }
    var lastRows by remember(activeId) { mutableIntStateOf(24) }
    val focusRequester = remember { FocusRequester() }
    val modifiersRef = remember { mutableStateOf(modifiers) }
    modifiersRef.value = modifiers

    val terminalExtraKeys = remember(state.terminalExtraKeysJson) { state.resolvedTerminalExtraKeys() }
    val sessionTargets = remember(state.liveStatuses, state.configs, state.ociContainers, openSessions) {
        val linuxNames = state.configs.associate { it.id to it.name }
        val ociNames = state.ociContainers.associate { it.id to it.name }
        val runningIds = state.liveStatuses.values.filter { it.state == "Running" }.map { it.id }
        (runningIds + openSessions).distinct().sorted().map { id ->
            id to (linuxNames[id] ?: ociNames[id] ?: state.liveStatuses[id]?.name ?: "#$id")
        }
    }

    val emulatorHolder = remember(activeId) {
        if (activeId == null) null else runCatching {
            TerminalEmulatorFactory.create(
                initialRows = lastRows,
                initialCols = lastCols,
                defaultForeground = semantic.terminalInk,
                defaultBackground = semantic.terminalCanvas,
                onKeyboardInput = { rawBytes ->
                    val (encoded, nextMods) = encodeTerminalInputBytes(rawBytes, modifiersRef.value)
                    modifiers = nextMods
                    modifiersRef.value = nextMods
                    vm.sendRawTerminalBytes(encoded, activeId)
                },
                onResize = { dims ->
                    lastCols = dims.columns
                    lastRows = dims.rows
                    vm.resizeTerminal(activeId, dims.columns, dims.rows)
                },
                onClipboardCopy = { text ->
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("AegisBox Terminal", text))
                    }
                },
                autoDetectUrls = true,
                boldAsBright = true,
                maxScrollbackLines = 4000,
            ).also { emu ->
                emu.applyColorScheme(AEGIS_ANSI_16_PALETTE, STUDIO_TERM_FG_ARGB, STUDIO_TERM_BG_ARGB)
            }
        }
    }

    val emulator: TerminalEmulator? = emulatorHolder?.getOrNull()
    var jvmFallbackText by remember(activeId) { mutableStateOf("") }

    DisposableEffect(Unit) { onDispose { imeVisible = false } }
    DisposableEffect(activeId, fontSizeSp) { onDispose { selectionController = null } }
    DisposableEffect(emulator) { onDispose { runCatching { emulator?.close() } } }
    LaunchedEffect(activeId) { if (activeId == null) imeVisible = false }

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
                if (chunk.instanceId == activeId && chunk.seq > maxReplayedSeq) feed(chunk.bytes)
            }
    }

    fun applyImeTransition(transition: TerminalImeTransition) {
        imeAllowed = transition.imeAllowed
        when (transition.action) {
            TerminalImeAction.NONE -> Unit
            TerminalImeAction.FOCUS_ONLY -> runCatching { focusRequester.requestFocus() }
            TerminalImeAction.FOCUS_AND_SHOW -> {
                runCatching { focusRequester.requestFocus() }
                keyboardController?.show()
            }
            TerminalImeAction.HIDE -> keyboardController?.hide()
        }
    }

    fun pasteFromClipboard() {
        if (activeId == null) return
        selectionController?.clearSelection()
        val clip = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull()
        if (clip.isNullOrEmpty()) {
            runCatching { Toast.makeText(context, R.string.terminal_clipboard_empty, Toast.LENGTH_SHORT).show() }
            return
        }
        if (emulator != null) emulator.pasteText(clip) else vm.sendTerminalBytes(clip)
        runCatching { focusRequester.requestFocus() }
    }

    fun handleExtraKey(keyId: ExtraKeyId) {
        val targetId = activeId ?: return
        when (keyId) {
            ExtraKeyId.PASTE -> pasteFromClipboard()
            ExtraKeyId.KEYBOARD -> applyImeTransition(TerminalImePolicy.onToggleIme(imeVisible))
            else -> encodeTerminalExtraKey(keyId, modifiers)?.let { bytes ->
                selectionController?.clearSelection()
                vm.sendRawTerminalBytes(bytes, targetId)
                modifiers = modifiers.consumeLatched()
                modifiersRef.value = modifiers
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TerminalToolbar(
            sessionTargets = sessionTargets,
            activeId = activeId,
            fontSizeSp = fontSizeSp,
            imeVisible = imeVisible,
            selectionActive = isSelecting,
            onSelectSession = { id ->
                imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible)
                vm.attachTerminal(id, lastCols, lastRows)
            },
            onDecreaseFont = {
                imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible)
                vm.setTerminalFontSizeSp((fontSizeSp - 1).coerceAtLeast(MIN_TERM_FONT_SP))
            },
            onIncreaseFont = {
                imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible)
                vm.setTerminalFontSizeSp((fontSizeSp + 1).coerceAtMost(MAX_TERM_FONT_SP))
            },
            onPaste = { pasteFromClipboard() },
            onToggleKeyboard = { applyImeTransition(TerminalImePolicy.onToggleIme(imeVisible)) },
            onResetTty = { activeId?.let { vm.resetTerminalTty(it) } },
            onReconnect = {
                imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible)
                activeId?.let { vm.attachTerminal(it, lastCols, lastRows, forceReconnect = true) }
            },
            onCloseSession = {
                imeAllowed = TerminalImePolicy.syncForRebuild(imeVisible)
                activeId?.let { vm.closePty(it) }
            },
            onSelectionPaste = { pasteFromClipboard() },
            onSelectionClear = { selectionController?.clearSelection() },
            onOpenExtraKeyEditor = { onOpenExtraKeyEditor("terminal") },
            showUsbAction = isDesktopHostRunning && usbState.hasEligibleDevices,
            usbAttachedCount = activeId?.let { usbState.attachedCountFor(it) } ?: 0,
            usbEligibleCount = usbState.devices.size,
            onOpenUsbDevices = { activeId?.let(onOpenUsbDevices) },
        )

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
                activeId == null -> Box(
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
                emulator != null -> key(activeId, fontSizeSp) {
                    Terminal(
                        terminalEmulator = emulator,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(activeId, fontSizeSp) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        val anyPressed = event.changes.any { it.pressed }
                                        isTerminalPointerDown = anyPressed
                                        if (!anyPressed && event.changes.any { it.changedToUpIgnoreConsumed() }) {
                                            terminalPointerReleaseSeq++
                                        }
                                    }
                                }
                            }
                            .testTag("termlib_canvas"),
                        typeface = Typeface.MONOSPACE,
                        initialFontSize = fontSizeSp.sp,
                        minFontSize = MIN_TERM_FONT_SP.sp,
                        maxFontSize = MAX_TERM_FONT_SP.sp,
                        backgroundColor = semantic.terminalCanvas,
                        foregroundColor = semantic.terminalInk,
                        selectionBackgroundColor = cs.primaryFixedDim,
                        selectionForegroundColor = cs.onPrimaryFixed,
                        keyboardEnabled = true,
                        showSoftKeyboard = imeAllowed,
                        focusRequester = focusRequester,
                        onTerminalTap = { applyImeTransition(TerminalImePolicy.onTerminalTap(imeVisible)) },
                        onImeVisibilityChanged = { visible -> imeVisible = visible },
                        onSelectionControllerAvailable = { controller -> selectionController = controller },
                        onPasteRequest = { pasteFromClipboard() },
                        onInterceptKey = { event -> interceptTerminalKey(selectionController, event) },
                    )
                }
                else -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("termlib_jvm_fallback")
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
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

        AegisExtraKeysBar(
            layout = terminalExtraKeys,
            modifiers = modifiers,
            onModifiersChange = { modifiers = it; modifiersRef.value = it },
            onKeyTriggered = { handleExtraKey(it) },
            enabled = activeId != null,
            respectCutout = true,
            onOpenCustomize = { onOpenExtraKeyEditor("terminal") },
            modifier = Modifier.testTag("terminal_extra_keys_bar"),
        )
    }
}
