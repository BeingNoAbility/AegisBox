package com.aegisbox.app.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.BuildConfig
import com.aegisbox.app.R
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors

@Composable
fun SettingsTab(
    state: AegisUiState,
    onSetVpnProxyMode: (String) -> Unit,
    onSetScreenOffFreezeDelay: (Int) -> Unit,
    onToggleBootAutoStart: () -> Unit,
    onResetBootBreaker: () -> Unit,
    onImportDriver: (Uri) -> Unit,
    onDeleteDriver: (String) -> Unit,
    onOpenRegistries: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onTracelessUninstall: () -> Unit,
) {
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
            onConfirm = {
                pendingDeleteDriver = null
                onDeleteDriver(driverName)
            },
            onDismiss = { pendingDeleteDriver = null },
            testTagPrefix = "delete_driver_$driverName",
        )
    }

    if (showUninstallConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_uninstall_title),
            message = stringResource(R.string.confirm_uninstall_body),
            confirmLabel = stringResource(R.string.settings_uninstall_btn),
            onConfirm = {
                showUninstallConfirm = false
                onTracelessUninstall()
            },
            onDismiss = { showUninstallConfirm = false },
            testTagPrefix = "confirm_uninstall",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Network & Proxy
        AegisCard {
            SectionHeader(stringResource(R.string.settings_network_title))
            Text(stringResource(R.string.settings_vpn_mode_label), color = AegisColors.Muted, fontSize = 12.sp)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    "auto" to stringResource(R.string.settings_vpn_auto),
                    "on" to stringResource(R.string.settings_vpn_on),
                    "off" to stringResource(R.string.settings_vpn_off),
                ).forEach { (mode, label) ->
                    FilterChip(
                        selected = state.vpnProxyMode == mode,
                        onClick = { onSetVpnProxyMode(mode) },
                        label = { Text(label, fontSize = 12.sp) },
                    )
                }
            }
            Text(stringResource(R.string.settings_vpn_desc), color = AegisColors.Muted, fontSize = 12.sp)
        }

        // 2. Power & Boot
        AegisCard {
            SectionHeader(stringResource(R.string.settings_power_title))
            Text(stringResource(R.string.settings_freeze_label), color = AegisColors.Muted, fontSize = 12.sp)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    15 to "15s",
                    60 to "60s",
                    300 to "5m",
                    0 to stringResource(R.string.settings_freeze_off),
                ).forEach { (sec, label) ->
                    FilterChip(
                        selected = state.screenOffFreezeDelaySec == sec,
                        onClick = { onSetScreenOffFreezeDelay(sec) },
                        label = { Text(label, fontSize = 12.sp) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.settings_boot_autostart),
                        color = AegisColors.OnSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(stringResource(R.string.settings_boot_autostart_desc), color = AegisColors.Muted, fontSize = 12.sp)
                }
                Switch(
                    checked = state.bootAutoStartEnabled,
                    onCheckedChange = { onToggleBootAutoStart() },
                )
            }
            if (state.bootCircuitTripped) {
                OutlinedButton(onClick = onResetBootBreaker) {
                    Text(stringResource(R.string.settings_reset_breaker), color = AegisColors.Red)
                }
            }
        }

        // 3. Graphics & External Drivers
        AegisCard {
            SectionHeader(stringResource(R.string.settings_graphics_title))
            Text(stringResource(R.string.settings_graphics_desc), color = AegisColors.Muted, fontSize = 12.sp)
            Button(
                onClick = { safDriverPicker.launch(arrayOf("*/*")) },
                enabled = !state.busy,
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
            ) {
                Text(stringResource(R.string.settings_import_driver), fontWeight = FontWeight.Bold)
            }
            if (state.driverProfiles.isEmpty()) {
                Text(stringResource(R.string.settings_no_drivers), color = AegisColors.Muted, fontSize = 12.sp)
            } else {
                state.driverProfiles.forEach { prof ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = prof,
                            modifier = Modifier.weight(1f),
                            color = AegisColors.Cyan,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        OutlinedButton(
                            modifier = Modifier.testTag("driver_remove_$prof"),
                            onClick = { pendingDeleteDriver = prof },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text(stringResource(R.string.action_remove), color = AegisColors.Red, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 4. Container Registries & 5. System Diagnostics Navigation Rows
        SettingsNavCard(
            icon = Icons.Rounded.CloudQueue,
            title = stringResource(R.string.settings_registries_title),
            subtitle = stringResource(R.string.settings_registries_subtitle),
            badge = if (state.ociMirrors.isNotEmpty() || state.ociRegistryCreds.isNotEmpty()) {
                "${state.ociMirrors.size + state.ociRegistryCreds.size}"
            } else null,
            onClick = onOpenRegistries,
        )

        SettingsNavCard(
            icon = Icons.Rounded.BugReport,
            title = stringResource(R.string.settings_diagnostics_title),
            subtitle = stringResource(R.string.settings_diagnostics_subtitle),
            badge = null,
            onClick = onOpenDiagnostics,
        )

        // 6. About
        AegisCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.settings_about_title), color = AegisColors.OnSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(stringResource(R.string.settings_about_subtitle), color = AegisColors.Muted, fontSize = 12.sp)
                }
                StatusPill("v${BuildConfig.VERSION_NAME}", AegisColors.Cyan)
            }
        }

        // 7. Danger Zone: One-Click Traceless Uninstall
        AegisCard(
            containerColor = AegisColors.DangerSurface,
            borderColor = AegisColors.Red.copy(alpha = 0.5f),
        ) {
            SectionHeader(stringResource(R.string.settings_uninstall_title))
            Text(stringResource(R.string.settings_uninstall_desc), color = AegisColors.Muted, fontSize = 12.sp)
            Button(
                modifier = Modifier.testTag("settings_uninstall_btn"),
                onClick = { showUninstallConfirm = true },
                enabled = !state.busy,
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Red, contentColor = AegisColors.Bg),
            ) {
                Text(stringResource(R.string.settings_uninstall_btn), fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SettingsNavCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badge: String?,
    onClick: () -> Unit,
) {
    AegisCard(onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = AegisColors.Cyan)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = AegisColors.OnSurface, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, color = AegisColors.Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (badge != null) {
                StatusPill(badge, AegisColors.Emerald)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = AegisColors.Muted)
        }
    }
}
