package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.KeyboardCommandKey
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AppUpdateUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.theme.tabular
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(
    state: AegisUiState,
    onSetThemeMode: (AegisThemeMode) -> Unit = {},
    onSetAppLanguage: (AppLanguageMode) -> Unit = {},
    onOpenDesktopDisplay: () -> Unit = {},
    onOpenInputSettings: () -> Unit = {},
    onOpenPowerSettings: () -> Unit = {},
    onOpenRegistries: () -> Unit = {},
    onOpenGraphicsDrivers: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onTracelessUninstall: () -> Unit = {},
    updateState: AppUpdateUiState = AppUpdateUiState.Idle,
    onCheckForUpdates: () -> Unit = {},
    onOpenReleasePage: (String) -> Unit = {},
    turnipInstalled: Boolean = false,
    supportsOfficialTurnip: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
) {
    val cs = MaterialTheme.colorScheme
    var showUninstallConfirm by remember { mutableStateOf(false) }

    if (showUninstallConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_uninstall_title),
            message = stringResource(R.string.confirm_uninstall_body),
            confirmLabel = stringResource(R.string.settings_uninstall_btn),
            onConfirm = { showUninstallConfirm = false; onTracelessUninstall() },
            onDismiss = { showUninstallConfirm = false },
            testTagPrefix = "confirm_uninstall",
        )
    }

    val segColors = aegisSegmentedButtonColors()

    val canvasLabel = when (DesktopCanvasOrientation.fromId(state.desktopCanvasOrientation)) {
        DesktopCanvasOrientation.LANDSCAPE -> stringResource(R.string.settings_desktop_canvas_landscape)
        DesktopCanvasOrientation.PORTRAIT -> stringResource(R.string.settings_desktop_canvas_portrait)
        DesktopCanvasOrientation.MATCH_WINDOW -> stringResource(R.string.settings_desktop_canvas_window)
    }
    val aspectOrScaleLabel = when (DesktopAspectMode.fromId(state.desktopAspectMode)) {
        DesktopAspectMode.FIXED_720P -> "720p"
        DesktopAspectMode.FIXED_1080P -> "1080p"
        DesktopAspectMode.AUTO_FIT -> "${DesktopDisplayScale.fromId(state.desktopDisplayScale).id}%"
    }
    val hudStyleLabel = when (DesktopHudStyle.fromId(state.desktopHudStyle)) {
        DesktopHudStyle.EDGE_TAB -> stringResource(R.string.settings_hud_style_edge_tab)
        DesktopHudStyle.BALL -> stringResource(R.string.settings_hud_style_ball)
        DesktopHudStyle.HIDDEN -> stringResource(R.string.settings_hud_style_hidden)
    }
    val desktopSummary = stringResource(
        R.string.settings_desktop_display_summary_fmt,
        canvasLabel,
        aspectOrScaleLabel,
        hudStyleLabel,
    )

    val inputModeLabel = when (DesktopInputMode.fromId(state.desktopInputMode)) {
        DesktopInputMode.TRACKPAD -> stringResource(R.string.workspace_trackpad_mode)
        DesktopInputMode.DIRECT_TOUCH -> stringResource(R.string.workspace_touch_mode)
    }
    val sensLabel = String.format(Locale.US, "%.1fx", state.desktopTouchSensitivity.coerceIn(0.4f, 2.5f))
    val inputSummary = stringResource(
        R.string.settings_input_terminal_summary_fmt,
        inputModeLabel,
        sensLabel,
        state.terminalFontSizeSp,
    )

    val freezeLabel = when {
        state.screenOffFreezeDelaySec <= 0 -> stringResource(R.string.settings_freeze_off)
        state.screenOffFreezeDelaySec == 300 -> "5m"
        else -> "${state.screenOffFreezeDelaySec}s"
    }
    val autoStartLabel = stringResource(
        if (state.bootAutoStartEnabled) R.string.settings_power_summary_on else R.string.settings_power_summary_off,
    )
    val powerSummary = stringResource(R.string.settings_power_summary_fmt, freezeLabel, autoStartLabel)

    val regCount = state.ociMirrors.size + state.ociRegistryCreds.size

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Appearance (Theme + Language inline)
        GroupedSettingsCard(title = stringResource(R.string.settings_appearance_title)) {
            SettingsSegmentedRow(
                options = listOf(
                    Triple(AegisThemeMode.SYSTEM, stringResource(R.string.settings_theme_system), "settings_theme_system"),
                    Triple(AegisThemeMode.LIGHT, stringResource(R.string.settings_theme_light), "settings_theme_light"),
                    Triple(AegisThemeMode.DARK, stringResource(R.string.settings_theme_dark), "settings_theme_dark"),
                ),
                selectedValue = state.themeMode,
                colors = segColors,
                onSelect = onSetThemeMode,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            )
            SettingsHairlineDivider()
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_language_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
                SettingsSegmentedRow(
                    options = listOf(
                        Triple(AppLanguageMode.SYSTEM, stringResource(R.string.settings_language_system), "settings_lang_system"),
                        Triple(AppLanguageMode.ENGLISH, stringResource(R.string.settings_language_en), "settings_lang_en"),
                        Triple(AppLanguageMode.SIMPLIFIED_CHINESE, stringResource(R.string.settings_language_zh), "settings_lang_zh"),
                    ),
                    selectedValue = state.appLanguageMode,
                    colors = segColors,
                    onSelect = onSetAppLanguage,
                )
            }
        }

        // 2. Workstation (3 calm drill-down rows with live dynamic summaries)
        GroupedSettingsCard(title = stringResource(R.string.settings_workstation_title)) {
            SettingsGroupRow(
                icon = Icons.Rounded.DesktopWindows,
                title = stringResource(R.string.settings_desktop_display_title),
                subtitle = desktopSummary,
                trailingText = null,
                modifier = Modifier.testTag("settings_row_desktop_display"),
                onClick = onOpenDesktopDisplay,
            )
            SettingsHairlineDivider()
            SettingsGroupRow(
                icon = Icons.Rounded.KeyboardCommandKey,
                title = stringResource(R.string.settings_input_terminal_title),
                subtitle = inputSummary,
                trailingText = null,
                modifier = Modifier.testTag("settings_row_input_terminal"),
                onClick = onOpenInputSettings,
            )
            SettingsHairlineDivider()
            SettingsGroupRow(
                icon = Icons.Rounded.PowerSettingsNew,
                title = stringResource(R.string.settings_power_title),
                subtitle = powerSummary,
                trailingText = null,
                modifier = Modifier.testTag("settings_row_power_boot"),
                onClick = onOpenPowerSettings,
            )
        }

        // 3. System & Advanced (Mirrors & Network, Graphics & Drivers, Diagnostics, About)
        GroupedSettingsCard(title = stringResource(R.string.settings_system_title)) {
            SettingsGroupRow(
                icon = Icons.Rounded.CloudQueue,
                title = stringResource(R.string.settings_mirrors_network_title),
                subtitle = stringResource(R.string.settings_mirrors_network_subtitle),
                trailingText = if (regCount > 0) regCount.toString() else null,
                modifier = Modifier.testTag("settings_row_mirrors_network"),
                onClick = onOpenRegistries,
            )
            SettingsHairlineDivider()
            SettingsGroupRow(
                icon = Icons.Rounded.Memory,
                title = stringResource(R.string.settings_graphics_title),
                subtitle = stringResource(R.string.settings_graphics_drivers_row_subtitle),
                trailingText = when {
                    turnipInstalled && supportsOfficialTurnip -> stringResource(R.string.settings_graphics_turnip_badge)
                    state.driverProfiles.isNotEmpty() -> state.driverProfiles.size.toString()
                    else -> null
                },
                modifier = Modifier.testTag("settings_row_graphics_drivers"),
                onClick = onOpenGraphicsDrivers,
            )
            SettingsHairlineDivider()
            SettingsGroupRow(
                icon = Icons.Rounded.BugReport,
                title = stringResource(R.string.settings_diagnostics_title),
                subtitle = stringResource(R.string.settings_diagnostics_subtitle),
                trailingText = null,
                modifier = Modifier.testTag("settings_row_diagnostics"),
                onClick = onOpenDiagnostics,
            )
            SettingsHairlineDivider()
            SettingsAboutSection(
                updateState = updateState,
                onCheckForUpdates = onCheckForUpdates,
                onOpenReleasePage = onOpenReleasePage,
            )
        }

        // 4. Calm Traceless Uninstall Entry (guarded by strict P0 DangerConfirmDialog)
        GroupedSettingsCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_uninstall_btn")
                    .clickable(enabled = !state.busy) { showUninstallConfirm = true }
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_uninstall_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (!state.busy) cs.error else cs.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.settings_uninstall_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
internal fun SettingsGroupRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailingText: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = cs.onSurfaceVariant)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailingText != null) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = cs.onSurfaceVariant,
            )
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun aegisSegmentedButtonColors(): SegmentedButtonColors {
    val cs = MaterialTheme.colorScheme
    return SegmentedButtonDefaults.colors(
        activeContainerColor = cs.secondaryContainer,
        activeContentColor = cs.onSecondaryContainer,
        inactiveContainerColor = cs.surfaceContainerLow,
        inactiveContentColor = cs.onSurfaceVariant,
        activeBorderColor = cs.outlineVariant,
        inactiveBorderColor = cs.outlineVariant,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> SettingsSegmentedRow(
    options: List<Triple<T, String, String?>>,
    selectedValue: T,
    colors: SegmentedButtonColors,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val haptics = LocalHapticFeedback.current
    SingleChoiceSegmentedButtonRow(modifier = modifier) {
        options.forEachIndexed { idx, (value, label, tag) ->
            SegmentedButton(
                modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
                selected = selectedValue == value,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelect(value)
                },
                shape = SegmentedButtonDefaults.itemShape(idx, options.size),
                colors = colors,
                icon = {},
            ) {
                Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
