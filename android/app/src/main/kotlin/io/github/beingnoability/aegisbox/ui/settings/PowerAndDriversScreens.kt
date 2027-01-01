package io.github.beingnoability.aegisbox.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing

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
            Spacer(Modifier.height(16.dp))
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
) {
    val cs = MaterialTheme.colorScheme
    var pendingDeleteDriver by remember { mutableStateOf<String?>(null) }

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
                        Text(
                            text = stringResource(R.string.settings_no_drivers),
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
