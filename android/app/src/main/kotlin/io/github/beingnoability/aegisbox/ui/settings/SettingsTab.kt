package io.github.beingnoability.aegisbox.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.BuildConfig
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.theme.tabular

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(
    state: AegisUiState,
    onSetThemeMode: (AegisThemeMode) -> Unit = {},
    onSetAppLanguage: (AppLanguageMode) -> Unit = {},
    onSetVpnProxyMode: (String) -> Unit,
    onSetScreenOffFreezeDelay: (Int) -> Unit,
    onToggleBootAutoStart: () -> Unit,
    onResetBootBreaker: () -> Unit,
    onImportDriver: (Uri) -> Unit,
    onDeleteDriver: (String) -> Unit,
    onOpenRegistries: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onTracelessUninstall: () -> Unit,
    onOpenExtraKeyEditor: (String) -> Unit = {},
    onSetDesktopInputMode: (String) -> Unit = {},
    onSetDesktopTouchSensitivity: (Float) -> Unit = {},
    onSetDesktopNaturalScroll: (Boolean) -> Unit = {},
    onSetDesktopZeroLatencyTap: (Boolean) -> Unit = {},
    onSetDesktopThreeFingerTap: (String) -> Unit = {},
    onSetDesktopCutoutSafeArea: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var pendingDeleteDriver by remember { mutableStateOf<String?>(null) }
    var showUninstallConfirm by remember { mutableStateOf(false) }

    val safDriverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDriver(uri)
    }

    pendingDeleteDriver?.let { driverName ->
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_driver_title),
            message = stringResource(R.string.confirm_delete_driver_body, driverName),
            confirmLabel = stringResource(R.string.action_remove),
            onConfirm = { pendingDeleteDriver = null; onDeleteDriver(driverName) },
            onDismiss = { pendingDeleteDriver = null },
            testTagPrefix = "delete_driver_$driverName",
        )
    }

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

    val segColors = SegmentedButtonDefaults.colors(
        activeContainerColor = cs.secondaryContainer,
        activeContentColor = cs.onSecondaryContainer,
        inactiveContainerColor = cs.surfaceContainerLow,
        inactiveContentColor = cs.onSurfaceVariant,
        activeBorderColor = cs.outlineVariant,
        inactiveBorderColor = cs.outlineVariant,
    )
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Appearance (Theme + Language)
        GroupedSettingsCard(title = stringResource(R.string.settings_appearance_title)) {
            val themes = listOf(
                Triple(AegisThemeMode.SYSTEM, stringResource(R.string.settings_theme_system), "settings_theme_system"),
                Triple(AegisThemeMode.LIGHT, stringResource(R.string.settings_theme_light), "settings_theme_light"),
                Triple(AegisThemeMode.DARK, stringResource(R.string.settings_theme_dark), "settings_theme_dark"),
            )
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                themes.forEachIndexed { idx, (mode, label, tag) ->
                    SegmentedButton(
                        modifier = Modifier.testTag(tag),
                        selected = state.themeMode == mode,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSetThemeMode(mode)
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, themes.size),
                        colors = segColors,
                        icon = {},
                    ) {
                        Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            SettingsHairlineDivider()
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.settings_language_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                val langs = listOf(
                    Triple(AppLanguageMode.SYSTEM, stringResource(R.string.settings_language_system), "settings_lang_system"),
                    Triple(AppLanguageMode.ENGLISH, stringResource(R.string.settings_language_en), "settings_lang_en"),
                    Triple(AppLanguageMode.SIMPLIFIED_CHINESE, stringResource(R.string.settings_language_zh), "settings_lang_zh"),
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    langs.forEachIndexed { idx, (mode, label, tag) ->
                        SegmentedButton(
                            modifier = Modifier.testTag(tag),
                            selected = state.appLanguageMode == mode,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSetAppLanguage(mode)
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, langs.size),
                            colors = segColors,
                            icon = {},
                        ) {
                            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        // 2. Network & Proxy
        GroupedSettingsCard(title = stringResource(R.string.settings_network_title)) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.settings_vpn_mode_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                val modes = listOf(
                    "auto" to stringResource(R.string.settings_vpn_auto),
                    "on" to stringResource(R.string.settings_vpn_on),
                    "off" to stringResource(R.string.settings_vpn_off),
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { idx, (mode, label) ->
                        SegmentedButton(
                            selected = state.vpnProxyMode == mode,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSetVpnProxyMode(mode)
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                            colors = segColors,
                            icon = {},
                        ) {
                            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(stringResource(R.string.settings_vpn_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
        }

        // 3. Power & Boot
        GroupedSettingsCard(title = stringResource(R.string.settings_power_title)) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.settings_freeze_label), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                val delays = listOf(
                    15 to "15s",
                    60 to "60s",
                    300 to "5m",
                    0 to stringResource(R.string.settings_freeze_off),
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    delays.forEachIndexed { idx, (sec, label) ->
                        SegmentedButton(
                            selected = state.screenOffFreezeDelaySec == sec,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSetScreenOffFreezeDelay(sec)
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, delays.size),
                            colors = segColors,
                            icon = {},
                        ) {
                            Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            SettingsHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.settings_boot_autostart), style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
                    Text(stringResource(R.string.settings_boot_autostart_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Switch(checked = state.bootAutoStartEnabled, onCheckedChange = { onToggleBootAutoStart() })
            }
            if (state.bootCircuitTripped) {
                SettingsHairlineDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onResetBootBreaker,
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                    ) { Text(stringResource(R.string.settings_reset_breaker), color = cs.error) }
                }
            }
        }

        // 4. Input & Extra Keys
        InputAndTouchSettingsCard(
            state = state,
            segColors = segColors,
            onOpenExtraKeyEditor = onOpenExtraKeyEditor,
            onSetDesktopInputMode = onSetDesktopInputMode,
            onSetDesktopTouchSensitivity = onSetDesktopTouchSensitivity,
            onSetDesktopNaturalScroll = onSetDesktopNaturalScroll,
            onSetDesktopZeroLatencyTap = onSetDesktopZeroLatencyTap,
            onSetDesktopThreeFingerTap = onSetDesktopThreeFingerTap,
            onSetDesktopCutoutSafeArea = onSetDesktopCutoutSafeArea,
        )

        // 5. Graphics & External Drivers
        GroupedSettingsCard(title = stringResource(R.string.settings_graphics_title)) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.settings_graphics_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                FilledTonalButton(
                    onClick = { safDriverPicker.launch(arrayOf("*/*")) },
                    enabled = !state.busy,
                    shape = btnShape,
                    colors = tonalColors,
                ) { Text(stringResource(R.string.settings_import_driver), fontWeight = FontWeight.Medium) }
                if (state.driverProfiles.isEmpty()) {
                    Text(stringResource(R.string.settings_no_drivers), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
            state.driverProfiles.forEach { prof ->
                SettingsHairlineDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = prof,
                        modifier = Modifier.weight(1f),
                        color = cs.onSurface,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedButton(
                        modifier = Modifier.testTag("driver_remove_$prof"),
                        onClick = { pendingDeleteDriver = prof },
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(stringResource(R.string.action_remove), color = cs.error, fontSize = 12.sp) }
                }
            }
        }

        // 5. Advanced & Maintenance (Registries + Diagnostics + About)
        GroupedSettingsCard(title = stringResource(R.string.settings_advanced_title)) {
            val regCount = state.ociMirrors.size + state.ociRegistryCreds.size
            SettingsGroupRow(
                icon = Icons.Rounded.CloudQueue,
                title = stringResource(R.string.settings_registries_title),
                subtitle = stringResource(R.string.settings_registries_subtitle),
                trailingText = if (regCount > 0) regCount.toString() else null,
                onClick = onOpenRegistries,
            )
            SettingsHairlineDivider()
            SettingsGroupRow(
                icon = Icons.Rounded.BugReport,
                title = stringResource(R.string.settings_diagnostics_title),
                subtitle = stringResource(R.string.settings_diagnostics_subtitle),
                trailingText = null,
                onClick = onOpenDiagnostics,
            )
            SettingsHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.settings_about_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    Text(stringResource(R.string.settings_about_subtitle), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                Text(
                    text = "v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = cs.onSurfaceVariant,
                )
            }
        }

        // 6. Calm Uninstall Entry (still guarded by strict P0 DangerConfirmDialog)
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
private fun SettingsGroupRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailingText: String?,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = cs.onSurfaceVariant)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (trailingText != null) {
            Text(trailingText, style = MaterialTheme.typography.labelMedium.tabular(), color = cs.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}
