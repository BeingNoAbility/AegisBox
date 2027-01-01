package io.github.beingnoability.aegisbox.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.theme.tabular

internal val TERMINAL_TOOLBAR_HEIGHT = 48.dp

/**
 * Fixed-height (`48dp`) terminal top toolbar switching in-place between [TerminalSessionToolbar]
 * and [TerminalSelectionActionBar] with zero height delta (preventing spurious `onResize`/`SIGWINCH`).
 */
@Composable
internal fun TerminalToolbar(
    sessionTargets: List<Pair<Int, String>>,
    activeId: Int?,
    fontSizeSp: Int,
    imeVisible: Boolean,
    selectionActive: Boolean,
    onSelectSession: (Int) -> Unit,
    onDecreaseFont: () -> Unit,
    onIncreaseFont: () -> Unit,
    onPaste: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onResetTty: () -> Unit,
    onReconnect: () -> Unit,
    onCloseSession: () -> Unit,
    onSelectionPaste: () -> Unit,
    onSelectionCopy: () -> Unit,
    onSelectionSelectScreen: () -> Unit,
    onSelectionClear: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenExtraKeyEditor: () -> Unit = {},
    showUsbAction: Boolean = false,
    usbAttachedCount: Int = 0,
    usbEligibleCount: Int = 0,
    onOpenUsbDevices: () -> Unit = {},
) {
    Box(
        modifier = modifier.fillMaxWidth().height(TERMINAL_TOOLBAR_HEIGHT).testTag("terminal_toolbar_host"),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (selectionActive) {
            TerminalSelectionActionBar(
                onPaste = onSelectionPaste,
                onCopy = onSelectionCopy,
                onSelectScreen = onSelectionSelectScreen,
                onClear = onSelectionClear,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            TerminalSessionToolbar(
                sessionTargets = sessionTargets, activeId = activeId, fontSizeSp = fontSizeSp,
                showSoftKeyboard = imeVisible, onSelectSession = onSelectSession,
                onDecreaseFont = onDecreaseFont, onIncreaseFont = onIncreaseFont,
                onToggleKeyboard = onToggleKeyboard, onResetTty = onResetTty,
                onReconnect = onReconnect, onCloseSession = onCloseSession,
                onPaste = onPaste, modifier = Modifier.fillMaxSize(),
                onOpenExtraKeyEditor = onOpenExtraKeyEditor,
                showUsbAction = showUsbAction, usbAttachedCount = usbAttachedCount,
                usbEligibleCount = usbEligibleCount, onOpenUsbDevices = onOpenUsbDevices,
            )
        }
    }
}

@Composable
internal fun TerminalSelectionActionBar(
    onPaste: () -> Unit,
    onCopy: () -> Unit,
    onSelectScreen: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val noFocus = Modifier.focusProperties { canFocus = false }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = modifier
                .clip(shape)
                .background(cs.surfaceContainerLow, shape)
                .border(0.75.dp, cs.outlineVariant, shape)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp)
                .testTag("terminal_selection_bar"),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onPaste,
                modifier = noFocus.height(34.dp).testTag("terminal_selection_paste_btn"),
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = cs.primaryContainer, contentColor = cs.onPrimaryContainer),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.terminal_paste), fontSize = 12.sp, maxLines = 1)
            }
            SelectionOutlineBtn(Icons.Rounded.ContentCopy, stringResource(R.string.terminal_copy), "terminal_selection_copy_btn", onCopy)
            SelectionOutlineBtn(Icons.Rounded.SelectAll, stringResource(R.string.terminal_select_screen), "terminal_selection_all_btn", onSelectScreen)
            ToolbarIconBtn(Icons.Rounded.Close, stringResource(R.string.terminal_clear_selection), cs.onSurfaceVariant, true, 34.dp, "terminal_selection_clear_btn", onClear)
        }
    }
}

@Composable
internal fun TerminalSessionToolbar(
    sessionTargets: List<Pair<Int, String>>,
    activeId: Int?,
    fontSizeSp: Int,
    showSoftKeyboard: Boolean,
    onSelectSession: (Int) -> Unit,
    onDecreaseFont: () -> Unit,
    onIncreaseFont: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onResetTty: () -> Unit,
    onReconnect: () -> Unit,
    onCloseSession: () -> Unit,
    onPaste: () -> Unit = {},
    modifier: Modifier = Modifier,
    onOpenExtraKeyEditor: () -> Unit = {},
    showUsbAction: Boolean = false,
    usbAttachedCount: Int = 0,
    usbEligibleCount: Int = 0,
    onOpenUsbDevices: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val noFocus = Modifier.focusProperties { canFocus = false }
    var menuExpanded by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = modifier.fillMaxWidth().height(TERMINAL_TOOLBAR_HEIGHT).testTag("terminal_session_toolbar"),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (sessionTargets.isEmpty()) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = stringResource(R.string.terminal_no_session_short),
                    color = cs.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            } else {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()).testTag("terminal_session_chips"),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    sessionTargets.forEach { (id, label) ->
                        val selected = activeId == id
                        FilterChip(
                            modifier = noFocus.testTag("pty_tab_$id"),
                            selected = selected,
                            onClick = { onSelectSession(id) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = cs.surfaceContainerLow, labelColor = cs.onSurface,
                                iconColor = cs.onSurfaceVariant, selectedContainerColor = cs.primary,
                                selectedLabelColor = cs.onPrimary, selectedLeadingIconColor = cs.onPrimary,
                            ),
                            border = FilterChipDefaults.filterChipBorder(enabled = true, selected = selected, borderColor = cs.outlineVariant, selectedBorderColor = cs.primary, borderWidth = 0.75.dp),
                            leadingIcon = { Icon(Icons.Rounded.Terminal, null, Modifier.size(14.dp)) },
                            label = { Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
            ToolbarIconBtn(Icons.Rounded.ContentPaste, stringResource(R.string.terminal_paste), cs.onSurfaceVariant, activeId != null, 34.dp, "terminal_paste_btn", onPaste)
            ToolbarIconBtn(
                Icons.Rounded.Keyboard,
                stringResource(R.string.workspace_keyboard),
                if (showSoftKeyboard) cs.primary else cs.onSurfaceVariant,
                activeId != null,
                34.dp,
                "terminal_keyboard_btn",
                onToggleKeyboard,
            )
            if (showUsbAction) {
                ToolbarIconBtn(
                    Icons.Rounded.Usb,
                    stringResource(R.string.usb_devices_cd),
                    if (usbAttachedCount > 0) cs.primary else cs.onSurfaceVariant,
                    true,
                    34.dp,
                    "terminal_usb_btn",
                    onOpenUsbDevices,
                )
            }
            Box {
                ToolbarIconBtn(
                    Icons.Rounded.MoreVert,
                    stringResource(R.string.terminal_more_actions_cd),
                    cs.onSurfaceVariant,
                    true,
                    34.dp,
                    "terminal_more_btn",
                ) { menuExpanded = true }
                TerminalMoreMenu(
                    expanded = menuExpanded,
                    activeId = activeId,
                    fontSizeSp = fontSizeSp,
                    showUsbAction = showUsbAction,
                    usbEligibleCount = usbEligibleCount,
                    onDismiss = { menuExpanded = false },
                    onDecreaseFont = onDecreaseFont,
                    onIncreaseFont = onIncreaseFont,
                    onOpenUsbDevices = { menuExpanded = false; onOpenUsbDevices() },
                    onOpenExtraKeyEditor = { menuExpanded = false; onOpenExtraKeyEditor() },
                    onResetTty = { menuExpanded = false; onResetTty() },
                    onReconnect = { menuExpanded = false; onReconnect() },
                    onCloseSession = { menuExpanded = false; onCloseSession() },
                )
            }
        }
    }
}

@Composable
private fun TerminalMoreMenu(
    expanded: Boolean,
    activeId: Int?,
    fontSizeSp: Int,
    showUsbAction: Boolean,
    usbEligibleCount: Int,
    onDismiss: () -> Unit,
    onDecreaseFont: () -> Unit,
    onIncreaseFont: () -> Unit,
    onOpenUsbDevices: () -> Unit,
    onOpenExtraKeyEditor: () -> Unit,
    onResetTty: () -> Unit,
    onReconnect: () -> Unit,
    onCloseSession: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerHigh,
        modifier = Modifier.testTag("terminal_more_menu"),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                modifier = Modifier.fillMaxWidth().widthIn(min = 224.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.terminal_font_size_label),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ToolbarFontBtn("A-", fontSizeSp > MIN_TERM_FONT_SP, "terminal_font_dec_btn", onDecreaseFont)
                Text(
                    text = "${fontSizeSp}sp",
                    modifier = Modifier.defaultMinSize(minWidth = 38.dp).testTag("terminal_font_value"),
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = cs.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
                ToolbarFontBtn("A+", fontSizeSp < MAX_TERM_FONT_SP, "terminal_font_inc_btn", onIncreaseFont)
            }
        }
        HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
        if (showUsbAction) {
            DropdownMenuItem(
                modifier = Modifier.testTag("terminal_menu_usb_devices"),
                leadingIcon = { Icon(Icons.Rounded.Usb, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.usb_devices_menu_count_fmt, usbEligibleCount), color = cs.onSurface) },
                onClick = onOpenUsbDevices,
            )
        }
        DropdownMenuItem(
            modifier = Modifier.testTag("terminal_menu_customize_keys"),
            leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
            text = { Text(stringResource(R.string.terminal_customize_keys), color = cs.onSurface) },
            onClick = onOpenExtraKeyEditor,
        )
        if (activeId != null) {
            DropdownMenuItem(
                modifier = Modifier.testTag("terminal_reset_tty_btn"),
                leadingIcon = { Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.terminal_reset_tty), color = cs.onSurface) },
                onClick = onResetTty,
            )
            DropdownMenuItem(
                modifier = Modifier.testTag("terminal_reconnect_btn"),
                leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.action_reconnect), color = cs.onSurface) },
                onClick = onReconnect,
            )
            HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
            DropdownMenuItem(
                modifier = Modifier.testTag("terminal_close_session_btn"),
                leadingIcon = { Icon(Icons.Rounded.Close, contentDescription = null, tint = cs.error, modifier = Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.workspace_close_session), color = cs.error) },
                onClick = onCloseSession,
            )
        }
    }
}

@Composable
private fun SelectionOutlineBtn(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.focusProperties { canFocus = false }.height(34.dp).testTag(tag),
        border = BorderStroke(0.75.dp, cs.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun ToolbarFontBtn(label: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.focusProperties { canFocus = false }.defaultMinSize(minWidth = 34.dp, minHeight = 30.dp).height(30.dp).testTag(tag),
        border = BorderStroke(0.75.dp, cs.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
    ) { Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1) }
}

@Composable
private fun ToolbarIconBtn(icon: ImageVector, contentDescription: String, tint: Color, enabled: Boolean, size: Dp, tag: String?, onClick: () -> Unit) {
    val mod = Modifier.focusProperties { canFocus = false }.size(size).let { if (tag != null) it.testTag(tag) else it }
    IconButton(onClick = onClick, enabled = enabled, modifier = mod) {
        Icon(icon, contentDescription = contentDescription, tint = if (enabled) tint else tint.copy(alpha = 0.38f), modifier = Modifier.size(18.dp))
    }
}
