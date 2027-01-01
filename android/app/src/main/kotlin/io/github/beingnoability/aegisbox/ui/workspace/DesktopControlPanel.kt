package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.ExternalInputUiState
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlin.math.roundToInt

@Immutable
internal data class ExternalInputHudBridge(
    val externalInput: ExternalInputUiState = ExternalInputUiState(),
    val onToggleCapture: () -> Unit = {},
) {
    val hasExternalInput: Boolean get() = externalInput.hasExternalDevices
    val captured: Boolean get() = externalInput.userGrabRequested || externalInput.captureActive
}

internal val LocalExternalInputHudBridge = compositionLocalOf { ExternalInputHudBridge() }

@Immutable
internal data class UsbHudBridge(
    val eligibleCount: Int = 0,
    val attachedCount: Int = 0,
    val onOpenUsbDevices: () -> Unit = {},
)

internal val LocalUsbHudBridge = compositionLocalOf { UsbHudBridge() }

private val TRANSFER_ACTION_IDS = listOf(
    DesktopHudActionId.PASTE,
    DesktopHudActionId.CLIPBOARD_SYNC,
    DesktopHudActionId.SEND_FILE,
    DesktopHudActionId.EXPORT_FILE,
)

private data class HudActionSpec(
    val icon: ImageVector,
    val label: String,
    val active: Boolean,
    val enabled: Boolean,
    val tag: String,
    val onClick: () -> Unit,
)

@Composable
internal fun DesktopControlPanel(
    desktop: DesktopUiState,
    showImeBar: Boolean,
    onToggleFullscreen: () -> Unit,
    onToggleTouchpad: () -> Unit,
    onSelectPreset: (String) -> Unit,
    onToggleFps: () -> Unit,
    onToggleIme: () -> Unit,
    onPasteClipboard: () -> Unit,
    onToggleExternalMonitor: (Int) -> Unit,
    onReconnect: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    containerWidthPx: Float = 1280f,
    containerHeightPx: Float = 720f,
    landscapeLocked: Boolean = false,
    onToggleRotate: () -> Unit = {},
    showExtraKeysBar: Boolean = false,
    onToggleExtraKeys: () -> Unit = {},
    onSelectAspectMode: (String) -> Unit = onSelectPreset,
    onSelectDisplayScale: (String) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onToggleCutoutSafeArea: () -> Unit = {},
    onOpenGestureGuide: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onOpenCustomizeKeys: () -> Unit = {},
    clipboardSyncEnabled: Boolean = false,
    canToggleClipboardSync: Boolean = false,
    canExchangeFiles: Boolean = false,
    onToggleClipboardSync: () -> Unit = {},
    onSendExchangeFile: () -> Unit = {},
    onExportExchangeFile: () -> Unit = {},
    onInteracted: () -> Unit = {},
    quickActions: List<DesktopHudActionId> = DesktopHudPolicy.DEFAULT_QUICK_ACTIONS,
    onOpenDisplaySettings: () -> Unit = {},
    externalInput: ExternalInputUiState = LocalExternalInputHudBridge.current.externalInput,
    onToggleExternalInputCapture: () -> Unit = LocalExternalInputHudBridge.current.onToggleCapture,
    usbBridge: UsbHudBridge = LocalUsbHudBridge.current,
) {
    val semantic = AegisTheme.semantic
    val density = LocalDensity.current
    val isLandscape = containerWidthPx > containerHeightPx && containerWidthPx >= with(density) { 540.dp.toPx() }
    val isTrackpad = DesktopInputMode.fromId(desktop.inputMode) == DesktopInputMode.TRACKPAD
    val refW = desktop.surfaceViewWidth.takeIf { it > 0 } ?: containerWidthPx.roundToInt().coerceAtLeast(1280)
    val refH = desktop.surfaceViewHeight.takeIf { it > 0 } ?: containerHeightPx.roundToInt().coerceAtLeast(720)
    val curAspect = DesktopAspectMode.fromId(desktop.aspectMode)
    val curScale = DesktopDisplayScale.fromId(desktop.displayScale)
    val curCanvas = DesktopCanvasOrientation.fromId(desktop.canvasOrientation)
    val previewTarget = DesktopResolutionPolicy.computeScaledResolution(
        refW, refH, curAspect, curScale, desktop.activeExternalDisplayId != null,
        curCanvas, desktop.refDisplayLongPx, desktop.refDisplayShortPx,
    )

    val effectiveQuick = quickActions.ifEmpty { DesktopHudPolicy.DEFAULT_QUICK_ACTIONS }
    val pinnedSet = remember(effectiveQuick) { effectiveQuick.toSet() }
    val unpinnedTransfers = remember(pinnedSet) { TRANSFER_ACTION_IDS.filter { it !in pinnedSet } }
    var overflowOpen by remember { mutableStateOf(false) }
    var displayExpanded by remember { mutableStateOf(false) }

    @Composable
    fun specOf(id: DesktopHudActionId): HudActionSpec = when (id) {
        DesktopHudActionId.FULLSCREEN -> HudActionSpec(
            if (desktop.desktopFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
            stringResource(if (desktop.desktopFullscreen) R.string.workspace_fullscreen_exit else R.string.workspace_fullscreen_enter),
            desktop.desktopFullscreen, true, "desktop_hud_fullscreen",
        ) { onToggleFullscreen(); onCollapse() }
        DesktopHudActionId.ROTATE -> HudActionSpec(
            Icons.Rounded.ScreenRotation,
            stringResource(if (desktop.desktopFullscreen) R.string.desktop_ctrl_rotate_screen else R.string.desktop_ctrl_rotate_canvas),
            if (desktop.desktopFullscreen) landscapeLocked else curCanvas == DesktopCanvasOrientation.LANDSCAPE,
            true, "desktop_hud_rotate",
        ) { onToggleRotate(); onCollapse() }
        DesktopHudActionId.INPUT_MODE -> HudActionSpec(
            if (isTrackpad) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
            stringResource(if (isTrackpad) R.string.workspace_trackpad_mode else R.string.workspace_touch_mode),
            isTrackpad, true, "desktop_hud_input_mode",
        ) { onToggleTouchpad(); onInteracted() }
        DesktopHudActionId.KEYBOARD -> HudActionSpec(
            Icons.Rounded.Keyboard, stringResource(R.string.workspace_keyboard), showImeBar, true, "desktop_hud_keyboard",
        ) { onToggleIme(); onCollapse() }
        DesktopHudActionId.EXTRA_KEYS -> HudActionSpec(
            Icons.Rounded.KeyboardCommandKey, stringResource(R.string.desktop_hud_extra_keys), showExtraKeysBar, true, "desktop_hud_extra_keys",
        ) { onToggleExtraKeys(); onCollapse() }
        DesktopHudActionId.PASTE -> HudActionSpec(
            Icons.Rounded.ContentPaste, stringResource(R.string.workspace_paste), false, desktop.desktopConnected, "desktop_hud_paste",
        ) { onPasteClipboard(); onCollapse() }
        DesktopHudActionId.CLIPBOARD_SYNC -> HudActionSpec(
            Icons.Rounded.Sync, stringResource(R.string.desktop_hud_clipboard_sync), clipboardSyncEnabled, canToggleClipboardSync, "desktop_hud_clipboard_sync",
        ) { onToggleClipboardSync(); onInteracted() }
        DesktopHudActionId.SEND_FILE -> HudActionSpec(
            Icons.Rounded.FileUpload, stringResource(R.string.desktop_hud_exchange_send), false, canExchangeFiles, "desktop_hud_exchange_send",
        ) { onCollapse(); onSendExchangeFile() }
        DesktopHudActionId.EXPORT_FILE -> HudActionSpec(
            Icons.Rounded.FileDownload, stringResource(R.string.desktop_hud_exchange_export), false, canExchangeFiles, "desktop_hud_exchange_export",
        ) { onCollapse(); onExportExchangeFile() }
        DesktopHudActionId.FPS -> HudActionSpec(
            Icons.Rounded.Speed, stringResource(if (desktop.showFpsOverlay) R.string.workspace_fps_hide else R.string.workspace_fps_show),
            desktop.showFpsOverlay, true, "desktop_hud_fps",
        ) { onToggleFps(); onInteracted() }
    }

    val quickSpecs = effectiveQuick.map { specOf(it) }
    val transferSpecs = unpinnedTransfers.map { specOf(it) }
    val displayShort = when {
        desktop.activeExternalDisplayId != null -> stringResource(R.string.desktop_aspect_auto_fit)
        curAspect == DesktopAspectMode.FIXED_720P -> "720p"
        curAspect == DesktopAspectMode.FIXED_1080P -> "1080p"
        else -> "${curScale.id}%"
    }

    Card(
        modifier = modifier
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .let { if (isLandscape) it.widthIn(min = 440.dp, max = 520.dp) else it.widthIn(min = 256.dp, max = 316.dp) }
            .heightIn(max = if (isLandscape) 440.dp else 560.dp)
            .testTag("desktop_hud_menu"),
        shape = RoundedCornerShape(AegisRadius.card),
        colors = CardDefaults.cardColors(containerColor = semantic.terminalCanvas.copy(alpha = 0.98f)),
        border = BorderStroke(0.75.dp, semantic.terminalBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.workspace_floating_controls),
                    color = semantic.terminalInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Box {
                    HudHeaderIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.desktop_hud_more_cd), "desktop_hud_more_btn") {
                        overflowOpen = true; onInteracted()
                    }
                    HudOverflowMenu(
                        expanded = overflowOpen,
                        showFps = desktop.showFpsOverlay,
                        externalInput = externalInput,
                        usbBridge = usbBridge,
                        onDismiss = { overflowOpen = false },
                        onToggleExternalInputCapture = {
                            overflowOpen = false
                            onToggleExternalInputCapture()
                            onCollapse()
                        },
                        onOpenUsbDevices = {
                            overflowOpen = false
                            onCollapse()
                            usbBridge.onOpenUsbDevices()
                        },
                        onToggleFps = { overflowOpen = false; onToggleFps(); onInteracted() },
                        onReconnect = { overflowOpen = false; onReconnect(); onCollapse() },
                        onOpenGuide = { overflowOpen = false; onOpenGestureGuide(); onCollapse() },
                        onOpenSettings = { overflowOpen = false; onOpenDisplaySettings(); onCollapse() },
                    )
                }
                HudHeaderIconButton(Icons.Rounded.Settings, stringResource(R.string.desktop_hud_display_settings), "desktop_hud_settings_btn") {
                    onOpenDisplaySettings(); onCollapse()
                }
                HudHeaderIconButton(Icons.Rounded.Close, stringResource(R.string.action_close)) { onCollapse() }
            }

            if (isLandscape) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    HudQuickActionsGrid(specs = quickSpecs, modifier = Modifier.weight(1f))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (transferSpecs.isNotEmpty()) HudTransferStrip(transferSpecs)
                        HudDisplaySection(
                            desktop, curAspect, curScale, curCanvas, refW, refH, previewTarget, showHeader = true,
                            onSelectAspectMode = { onSelectAspectMode(it); onInteracted() },
                            onSelectDisplayScale = { onSelectDisplayScale(it); onInteracted() },
                        )
                        HudExternalMonitorButtons(desktop, onToggleExternalMonitor, onCollapse)
                    }
                }
            } else {
                HudQuickActionsGrid(specs = quickSpecs, modifier = Modifier.fillMaxWidth())
                if (transferSpecs.isNotEmpty()) HudTransferStrip(transferSpecs)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AegisRadius.control))
                            .background(semantic.terminalInk.copy(alpha = 0.06f))
                            .border(0.75.dp, semantic.terminalBorder.copy(alpha = 0.6f), RoundedCornerShape(AegisRadius.control))
                            .testTag("desktop_hud_display_accordion")
                            .clickable(role = Role.Button) { displayExpanded = !displayExpanded; onInteracted() }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.desktop_hud_display_summary_fmt, previewTarget.width, previewTarget.height, displayShort),
                            style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
                            color = semantic.terminalInk.copy(alpha = 0.88f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}.testTag("desktop_hud_computed_res"),
                        )
                        Icon(
                            if (displayExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null, tint = semantic.terminalInk.copy(alpha = 0.68f), modifier = Modifier.size(16.dp),
                        )
                    }
                    if (displayExpanded) {
                        HudDisplaySection(
                            desktop, curAspect, curScale, curCanvas, refW, refH, previewTarget, showHeader = false,
                            onSelectAspectMode = { onSelectAspectMode(it); onInteracted() },
                            onSelectDisplayScale = { onSelectDisplayScale(it); onInteracted() },
                        )
                    }
                }
                HudExternalMonitorButtons(desktop, onToggleExternalMonitor, onCollapse)
            }
        }
    }
}

@Composable
private fun HudOverflowMenu(
    expanded: Boolean,
    showFps: Boolean,
    externalInput: ExternalInputUiState,
    usbBridge: UsbHudBridge,
    onDismiss: () -> Unit,
    onToggleExternalInputCapture: () -> Unit,
    onOpenUsbDevices: () -> Unit,
    onToggleFps: () -> Unit,
    onReconnect: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        if (externalInput.hasExternalDevices) {
            val captured = externalInput.userGrabRequested || externalInput.captureActive
            DropdownMenuItem(
                modifier = Modifier.testTag("desktop_hud_overflow_ext_input"),
                leadingIcon = {
                    Icon(
                        if (externalInput.hasExternalKeyboard) Icons.Rounded.Keyboard else Icons.Rounded.Mouse,
                        null,
                        Modifier.size(18.dp),
                    )
                },
                text = {
                    Text(
                        stringResource(
                            if (captured) R.string.desktop_ext_input_release_action
                            else externalInputCaptureLabelRes(externalInput),
                        ),
                        fontSize = 13.sp,
                    )
                },
                onClick = onToggleExternalInputCapture,
            )
        }
        if (usbBridge.eligibleCount > 0) {
            DropdownMenuItem(
                modifier = Modifier.testTag("desktop_hud_overflow_usb"),
                leadingIcon = { Icon(Icons.Rounded.Usb, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.usb_devices_menu_count_fmt, usbBridge.eligibleCount), fontSize = 13.sp) },
                onClick = onOpenUsbDevices,
            )
        }
        DropdownMenuItem(
            modifier = Modifier.testTag("desktop_hud_overflow_fps"),
            leadingIcon = { Icon(Icons.Rounded.Speed, null, Modifier.size(18.dp)) },
            text = { Text(stringResource(if (showFps) R.string.workspace_fps_hide else R.string.workspace_fps_show), fontSize = 13.sp) },
            onClick = onToggleFps,
        )
        DropdownMenuItem(
            modifier = Modifier.testTag("desktop_hud_overflow_reconnect"),
            leadingIcon = { Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp)) },
            text = { Text(stringResource(R.string.action_reconnect), fontSize = 13.sp) },
            onClick = onReconnect,
        )
        DropdownMenuItem(
            modifier = Modifier.testTag("desktop_gesture_guide_btn"),
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.HelpOutline, null, Modifier.size(18.dp)) },
            text = { Text(stringResource(R.string.desktop_gesture_guide_btn), fontSize = 13.sp) },
            onClick = onOpenGuide,
        )
        HorizontalDivider(thickness = 0.5.dp)
        DropdownMenuItem(
            modifier = Modifier.testTag("desktop_hud_overflow_display_settings"),
            leadingIcon = { Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp)) },
            text = { Text(stringResource(R.string.desktop_hud_display_settings), fontSize = 13.sp) },
            onClick = onOpenSettings,
        )
    }
}

@Composable
private fun HudHeaderIconButton(icon: ImageVector, contentDescription: String, tag: String? = null, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
            .let { if (tag != null) it.testTag(tag) else it }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = AegisTheme.semantic.terminalInk.copy(alpha = 0.78f), modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun HudQuickActionsGrid(specs: List<HudActionSpec>, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        specs.chunked(2).forEach { rowSpecs ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                rowSpecs.forEach { HudActionChip(spec = it, isTile = true, modifier = Modifier.weight(1f)) }
                if (rowSpecs.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HudTransferStrip(specs: List<HudActionSpec>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.desktop_hud_section_transfer),
            color = AegisTheme.semantic.terminalInk.copy(alpha = 0.62f),
            fontSize = 11.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.testTag("desktop_hud_section_transfer"),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            specs.forEach { HudActionChip(spec = it, isTile = false) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HudDisplaySection(
    desktop: DesktopUiState,
    curAspect: DesktopAspectMode,
    curScale: DesktopDisplayScale,
    curCanvas: DesktopCanvasOrientation,
    refW: Int,
    refH: Int,
    previewTarget: DesktopRenderTarget,
    showHeader: Boolean,
    onSelectAspectMode: (String) -> Unit,
    onSelectDisplayScale: (String) -> Unit,
) {
    val semantic = AegisTheme.semantic
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showHeader) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.desktop_aspect_mode_label), color = semantic.terminalInk.copy(alpha = 0.62f), fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Text(
                    "${previewTarget.width}×${previewTarget.height}",
                    style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
                    color = semantic.terminalInk.copy(alpha = 0.86f),
                    modifier = Modifier.testTag("desktop_hud_computed_res"),
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(
                DesktopAspectMode.AUTO_FIT to stringResource(R.string.desktop_aspect_auto_fit),
                DesktopAspectMode.FIXED_720P to stringResource(R.string.desktop_aspect_720p),
                DesktopAspectMode.FIXED_1080P to stringResource(R.string.desktop_aspect_1080p),
            ).forEach { (mode, label) ->
                HudChipButton(label, curAspect == mode, "desktop_aspect_${mode.id}") { onSelectAspectMode(mode.id) }
            }
        }
        if (curAspect == DesktopAspectMode.AUTO_FIT && desktop.activeExternalDisplayId == null) {
            Text(stringResource(R.string.desktop_scale_label), color = semantic.terminalInk.copy(alpha = 0.62f), fontSize = 10.sp, fontWeight = FontWeight.Medium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                DesktopDisplayScale.entries.forEach { scale ->
                    val t = DesktopResolutionPolicy.computeScaledResolution(
                        refW, refH, DesktopAspectMode.AUTO_FIT, scale, false, curCanvas, desktop.refDisplayLongPx, desktop.refDisplayShortPx,
                    )
                    HudChipButton("${scale.id}% · ${t.width}×${t.height}", curScale == scale, "desktop_scale_${scale.id}") {
                        onSelectDisplayScale(scale.id)
                    }
                }
            }
        }
    }
}

@Composable
private fun HudExternalMonitorButtons(desktop: DesktopUiState, onToggle: (Int) -> Unit, onCollapse: () -> Unit) {
    desktop.externalMonitors.forEach { mon ->
        val active = desktop.activeExternalDisplayId == mon.displayId
        val label = if (active) stringResource(R.string.workspace_external_disconnect)
        else "${stringResource(R.string.workspace_external_display)} ${mon.width}×${mon.height}"
        HudActionChip(
            HudActionSpec(Icons.Rounded.DesktopWindows, label, active, true, "desktop_hud_ext_${mon.displayId}") {
                onToggle(mon.displayId); onCollapse()
            },
            isTile = false,
        )
    }
}

@Composable
private fun HudActionChip(spec: HudActionSpec, isTile: Boolean, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val shape = RoundedCornerShape(if (isTile) AegisRadius.control else AegisRadius.pill)
    val container = when {
        !spec.enabled -> semantic.terminalInk.copy(alpha = 0.04f)
        spec.active -> cs.primary
        else -> semantic.terminalInk.copy(alpha = if (isTile) 0.09f else 0.08f)
    }
    val content = when {
        !spec.enabled -> semantic.terminalInk.copy(alpha = 0.38f)
        spec.active -> cs.onPrimary
        else -> semantic.terminalInk
    }
    Row(
        modifier = modifier
            .heightIn(min = if (isTile) 34.dp else 28.dp)
            .clip(shape)
            .background(container)
            .border(0.75.dp, if (spec.active && spec.enabled) cs.primary else Color.Transparent, shape)
            .testTag(spec.tag)
            .clickable(enabled = spec.enabled, role = Role.Button, onClick = spec.onClick)
            .padding(horizontal = if (isTile) 8.dp else 9.dp, vertical = if (isTile) 6.dp else 4.dp),
        horizontalArrangement = Arrangement.spacedBy(if (isTile) 5.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(spec.icon, contentDescription = null, tint = content, modifier = Modifier.size(if (isTile) 14.dp else 13.dp))
        Text(spec.label, color = content, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun HudChipButton(label: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val shape = RoundedCornerShape(AegisRadius.pill)
    Box(
        modifier = Modifier
            .heightIn(min = 26.dp)
            .clip(shape)
            .background(if (selected) cs.primary else semantic.terminalInk.copy(alpha = 0.08f))
            .border(0.75.dp, if (selected) cs.primary else Color.Transparent, shape)
            .testTag(tag)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.tabular().copy(fontFamily = FontFamily.Monospace),
            color = if (selected) cs.onPrimary else semantic.terminalInk,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
