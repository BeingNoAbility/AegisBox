package io.github.beingnoability.aegisbox.ui.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.TurnipRuntimePhase
import io.github.beingnoability.aegisbox.ui.TurnipRuntimeUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PowerSettingsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onSetScreenOffFreezeDelay: (Int) -> Unit = {},
    onToggleBootAutoStart: () -> Unit = {},
    onResetBootBreaker: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val segColors = aegisSegmentedButtonColors()
    val btnShape = RoundedCornerShape(AegisRadius.control)

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_power_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            GroupedSettingsCard {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_freeze_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                    )
                    SettingsSegmentedRow(
                        options = listOf(
                            Triple(15, "15s", "settings_freeze_15"),
                            Triple(60, "60s", "settings_freeze_60"),
                            Triple(300, "5m", "settings_freeze_300"),
                            Triple(0, stringResource(R.string.settings_freeze_off), "settings_freeze_0"),
                        ),
                        selectedValue = state.screenOffFreezeDelaySec,
                        colors = segColors,
                        onSelect = onSetScreenOffFreezeDelay,
                    )
                }
                SettingsHairlineDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.settings_boot_autostart),
                            style = MaterialTheme.typography.bodyLarge,
                            color = cs.onSurface,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(R.string.settings_boot_autostart_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Switch(
                        modifier = Modifier.testTag("settings_boot_autostart_switch"),
                        checked = state.bootAutoStartEnabled,
                        onCheckedChange = { onToggleBootAutoStart() },
                    )
                }
                if (state.bootCircuitTripped) {
                    SettingsHairlineDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            modifier = Modifier.testTag("settings_reset_breaker_btn"),
                            onClick = onResetBootBreaker,
                            shape = btnShape,
                            border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                        ) {
                            Text(stringResource(R.string.settings_reset_breaker), color = cs.error)
                        }
                    }
                }
            }
            BatteryOptimizationCard()
            Spacer(Modifier.height(16.dp))
        }
    }
}

internal fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

internal fun openBatteryOptimizationSettings(context: Context) {
    val flags = if (context is Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK
    val primary = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(flags)
    val openFallback = {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(flags)
        }
        try {
            context.startActivity(fallback)
        } catch (_: ActivityNotFoundException) {
            // No compatible settings handler on this ROM
        } catch (_: SecurityException) {
            // Restricted ROM profile blocked settings launch
        }
    }
    try {
        context.startActivity(primary)
    } catch (_: ActivityNotFoundException) {
        openFallback()
    } catch (_: SecurityException) {
        openFallback()
    }
}

@Composable
private fun BatteryOptimizationCard() {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )
    var ignoringBatteryOpt by remember(context) { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBatteryOpt = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    GroupedSettingsCard(modifier = Modifier.testTag("settings_battery_opt_card")) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_battery_opt_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                StatusPill(
                    text = stringResource(
                        if (ignoringBatteryOpt) R.string.settings_battery_opt_unrestricted
                        else R.string.settings_battery_opt_restricted,
                    ),
                    color = if (ignoringBatteryOpt) semantic.statusRunning else semantic.statusPaused,
                    modifier = Modifier.semantics(mergeDescendants = true) {}.testTag("settings_battery_opt_status"),
                )
            }
            Text(
                text = stringResource(R.string.settings_battery_opt_desc),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
            FilledTonalButton(
                modifier = Modifier.testTag("settings_battery_opt_btn"),
                onClick = { openBatteryOptimizationSettings(context) },
                shape = btnShape,
                colors = tonalColors,
            ) {
                Text(
                    text = stringResource(
                        if (ignoringBatteryOpt) R.string.settings_battery_opt_manage_btn
                        else R.string.settings_battery_opt_allow_btn,
                    ),
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GraphicsDriversSettingsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onImportDriver: (Uri) -> Unit = {},
    onDeleteDriver: (String) -> Unit = {},
    turnipState: TurnipRuntimeUiState = TurnipRuntimeUiState(),
    supportsOfficialTurnip: Boolean = false,
    onDownloadTurnip: () -> Unit = {},
    onCancelTurnip: () -> Unit = {},
    onCheckTurnipUpdate: () -> Unit = {},
    onRemoveTurnip: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    var pendingDeleteDriver by remember { mutableStateOf<String?>(null) }
    var showRemoveTurnipConfirm by remember { mutableStateOf(false) }

    val safDriverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDriver(uri)
    }

    if (showRemoveTurnipConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.turnip_confirm_remove_title),
            message = stringResource(R.string.turnip_confirm_remove_body),
            confirmLabel = stringResource(R.string.action_remove),
            onConfirm = { showRemoveTurnipConfirm = false; onRemoveTurnip() },
            onDismiss = { showRemoveTurnipConfirm = false },
            testTagPrefix = "remove_official_turnip",
        )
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

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_graphics_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            if (supportsOfficialTurnip || turnipState.installed) {
                OfficialTurnipCard(
                    turnipState = turnipState,
                    onDownloadTurnip = onDownloadTurnip,
                    onCancelTurnip = onCancelTurnip,
                    onCheckTurnipUpdate = onCheckTurnipUpdate,
                    onRequestRemove = { showRemoveTurnipConfirm = true },
                )
            }
            GroupedSettingsCard {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_graphics_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        modifier = Modifier.testTag("settings_import_driver_btn"),
                        onClick = { safDriverPicker.launch(arrayOf("*/*")) },
                        enabled = !state.busy,
                        shape = btnShape,
                        colors = tonalColors,
                    ) {
                        Text(stringResource(R.string.settings_import_driver), fontWeight = FontWeight.Medium)
                    }
                    if (state.driverProfiles.isEmpty()) {
                        val emptyText = when {
                            turnipState.installed && turnipState.installedVersion.isNotBlank() ->
                                stringResource(R.string.settings_no_drivers_turnip_active_fmt, turnipState.installedVersion)
                            turnipState.installed ->
                                stringResource(R.string.settings_no_drivers_turnip_active)
                            else ->
                                stringResource(R.string.settings_no_drivers)
                        }
                        Text(
                            text = emptyText,
                            modifier = Modifier.testTag("settings_custom_drivers_empty_note"),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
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
                        ) {
                            Text(stringResource(R.string.action_remove), color = cs.error, fontSize = 12.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OfficialTurnipCard(
    turnipState: TurnipRuntimeUiState,
    onDownloadTurnip: () -> Unit,
    onCancelTurnip: () -> Unit,
    onCheckTurnipUpdate: () -> Unit,
    onRequestRemove: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )
    val hasUpdate = turnipState.installed && turnipState.availableVersion != null
    val pillText = when {
        hasUpdate -> stringResource(R.string.turnip_status_update_available)
        turnipState.installed && turnipState.installedVersion.isNotBlank() ->
            stringResource(R.string.turnip_status_installed_fmt, turnipState.installedVersion)
        turnipState.installed -> stringResource(R.string.settings_graphics_turnip_badge)
        else -> stringResource(R.string.turnip_status_not_installed)
    }
    val pillColor = when {
        hasUpdate -> cs.primary
        turnipState.installed -> semantic.statusRunning
        else -> cs.onSurfaceVariant
    }

    GroupedSettingsCard(modifier = Modifier.testTag("official_turnip_card")) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.turnip_card_title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                StatusPill(
                    text = pillText,
                    color = pillColor,
                    modifier = Modifier.semantics(mergeDescendants = true) {}.testTag("official_turnip_status_pill"),
                )
            }
            Text(stringResource(R.string.turnip_card_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)

            if (turnipState.phase != TurnipRuntimePhase.IDLE) {
                val p = turnipState.progress
                val barMod = Modifier.fillMaxWidth().testTag("official_turnip_progress")
                if (p != null) {
                    LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, modifier = barMod, color = cs.primary, trackColor = cs.surfaceContainerHighest)
                } else {
                    LinearProgressIndicator(modifier = barMod, color = cs.primary, trackColor = cs.surfaceContainerHighest)
                }
                val phaseLabel = when (turnipState.phase) {
                    TurnipRuntimePhase.CHECKING -> stringResource(R.string.turnip_phase_checking)
                    TurnipRuntimePhase.DOWNLOADING -> when {
                        turnipState.totalBytes > 0L -> stringResource(R.string.turnip_phase_downloading_pct, turnipState.bytesRead / 1_048_576.0, turnipState.totalBytes / 1_048_576.0)
                        turnipState.bytesRead > 0L -> stringResource(R.string.turnip_phase_downloading_mb, turnipState.bytesRead / 1_048_576.0)
                        else -> stringResource(R.string.turnip_phase_downloading)
                    }
                    TurnipRuntimePhase.VERIFYING -> stringResource(R.string.turnip_phase_verifying)
                    TurnipRuntimePhase.REMOVING -> stringResource(R.string.turnip_phase_removing)
                    TurnipRuntimePhase.IDLE -> ""
                }
                Text(phaseLabel, style = MaterialTheme.typography.bodySmall.tabular(), color = cs.onSurfaceVariant)
                if (turnipState.phase == TurnipRuntimePhase.CHECKING || turnipState.phase == TurnipRuntimePhase.DOWNLOADING) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(modifier = Modifier.testTag("turnip_cancel_btn"), onClick = onCancelTurnip, shape = btnShape) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                }
            } else if (!turnipState.installed) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.testTag("turnip_download_btn"), onClick = onDownloadTurnip, shape = btnShape) {
                        Text(stringResource(R.string.turnip_download_enable_btn), fontWeight = FontWeight.Medium)
                    }
                }
            } else {
                val sizeMb = turnipState.installedBytes / 1_048_576.0
                val metaText = if (turnipState.mesaVersion.isNotBlank()) {
                    stringResource(R.string.turnip_meta_version_size_fmt, turnipState.mesaVersion, sizeMb)
                } else {
                    stringResource(R.string.turnip_meta_size_only_fmt, sizeMb)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(metaText, style = MaterialTheme.typography.bodySmall.tabular(), color = cs.onSurfaceVariant, modifier = Modifier.testTag("official_turnip_meta"))
                    if (turnipState.upToDateChecked && turnipState.availableVersion == null) {
                        Text(stringResource(R.string.turnip_up_to_date), style = MaterialTheme.typography.labelSmall, color = semantic.statusRunning, modifier = Modifier.testTag("official_turnip_up_to_date"))
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val nextVer = turnipState.availableVersion
                    if (nextVer != null) {
                        Button(modifier = Modifier.testTag("turnip_update_btn"), onClick = onDownloadTurnip, shape = btnShape) {
                            Text(stringResource(R.string.turnip_update_to_fmt, nextVer), fontWeight = FontWeight.Medium)
                        }
                    } else {
                        FilledTonalButton(modifier = Modifier.testTag("turnip_update_btn"), onClick = onCheckTurnipUpdate, shape = btnShape, colors = tonalColors) {
                            Text(stringResource(R.string.turnip_check_updates_btn), fontWeight = FontWeight.Medium)
                        }
                    }
                    OutlinedButton(
                        modifier = Modifier.testTag("turnip_remove_btn"),
                        onClick = onRequestRemove,
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                    ) {
                        Text(stringResource(R.string.action_remove), color = cs.error)
                    }
                }
            }

            turnipState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = cs.error, modifier = Modifier.testTag("official_turnip_error"))
            }
        }
    }
}
