package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.linux.DistroMirrorPickerSheet
import io.github.beingnoability.aegisbox.ui.linux.formatMirrorSummaryLabel
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegistrySettingsScreen(
    mirrors: List<String>,
    creds: List<RegistryCredSummary>,
    onBack: () -> Unit,
    onSaveMirrors: (List<String>) -> Unit,
    onSaveCred: (String, String, String) -> Unit,
    onDeleteCred: (String) -> Unit,
    defaultDistroMirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
    deviceArch: String = VaultPaths.deviceArch(),
    mirrorSpeedState: DistroMirrorSpeedUiState = DistroMirrorSpeedUiState(),
    onLoadCachedMirrorSpeeds: () -> Unit = {},
    onRunMirrorSpeedTest: () -> Unit = {},
    onCancelMirrorSpeedTest: () -> Unit = {},
    onSetDefaultDistroMirror: (String) -> Unit = {},
    vpnProxyMode: String = "auto",
    transparentNetActive: Boolean = false,
    onSetVpnProxyMode: (String) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    var showDistroMirrorSheet by remember { mutableStateOf(false) }
    var mirrorList by remember(mirrors) { mutableStateOf(mirrors) }
    var mirrorInput by remember { mutableStateOf("") }
    var mirrorErrorRes by remember { mutableStateOf<Pair<Int, String?>?>(null) }
    var credHost by remember { mutableStateOf("") }
    var credUser by remember { mutableStateOf("") }
    var credPass by remember { mutableStateOf("") }
    var credErrorRes by remember { mutableStateOf<Int?>(null) }
    var pendingDeleteCred by remember { mutableStateOf<String?>(null) }

    pendingDeleteCred?.let { host ->
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_cred_title),
            message = stringResource(R.string.confirm_delete_cred_body, host),
            confirmLabel = stringResource(R.string.action_remove),
            onConfirm = { pendingDeleteCred = null; onDeleteCred(host) },
            onDismiss = { pendingDeleteCred = null },
            testTagPrefix = "delete_cred_$host",
        )
    }

    if (showDistroMirrorSheet) {
        DistroMirrorPickerSheet(
            distroId = null,
            arch = deviceArch,
            selectedMirrorId = defaultDistroMirrorId,
            globalDefaultId = defaultDistroMirrorId,
            allowInheritDefault = false,
            allowCustomUrl = false,
            speedState = mirrorSpeedState,
            onLoadCached = onLoadCachedMirrorSpeeds,
            onRunSpeedTest = { onRunMirrorSpeedTest() },
            onCancelSpeedTest = onCancelMirrorSpeedTest,
            onSelectMirror = { mId, _ -> onSetDefaultDistroMirror(mId) },
            onDismiss = { showDistroMirrorSheet = false },
        )
    }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_mirrors_network_title)) },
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
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            GroupedSettingsCard(title = stringResource(R.string.mirror_global_section_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.mirror_global_section_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = formatMirrorSummaryLabel(
                                distroId = null,
                                arch = deviceArch,
                                selectedMirrorId = defaultDistroMirrorId,
                                customMirrorUrl = "",
                                globalDefaultId = defaultDistroMirrorId,
                            ),
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f).testTag("settings_default_distro_mirror_value"),
                        )
                        FilledTonalButton(
                            modifier = Modifier.testTag("settings_default_distro_mirror_btn"),
                            onClick = { showDistroMirrorSheet = true },
                            shape = btnShape,
                            colors = tonalColors,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text(stringResource(R.string.mirror_global_select_btn), fontSize = 12.sp, fontWeight = FontWeight.Medium) }
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.reg_mirrors_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.reg_mirrors_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("docker.1ms.run", "docker.m.daocloud.io").forEach { preset ->
                            val added = preset in mirrorList
                            FilledTonalButton(
                                modifier = Modifier.testTag("reg_preset_mirror_$preset"),
                                enabled = !added,
                                onClick = {
                                    val next = mirrorList + preset
                                    mirrorList = next
                                    onSaveMirrors(next)
                                },
                                shape = btnShape,
                                colors = tonalColors,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text(if (added) "✓ $preset" else "+ $preset", fontSize = 11.sp) }
                        }
                    }
                    if (mirrorList.isEmpty()) {
                        Text(stringResource(R.string.reg_mirrors_empty), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    } else {
                        mirrorList.forEach { m ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("https://$m", color = cs.onSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                OutlinedButton(
                                    onClick = {
                                        val next = mirrorList.filterNot { it == m }
                                        mirrorList = next
                                        onSaveMirrors(next)
                                    },
                                    shape = btnShape,
                                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text(stringResource(R.string.action_remove), color = cs.error, fontSize = 11.sp) }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = mirrorInput,
                            onValueChange = { mirrorInput = it; mirrorErrorRes = null },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = btnShape,
                            label = { Text(stringResource(R.string.reg_mirror_hostname_label), fontSize = 12.sp) },
                            colors = aegisTextFieldColors(),
                        )
                        Button(
                            shape = btnShape,
                            onClick = {
                                val clean = mirrorInput.trim()
                                    .removePrefix("https://")
                                    .removePrefix("http://")
                                    .trimEnd('/')
                                    .lowercase()
                                if (clean.isEmpty()) {
                                    mirrorErrorRes = R.string.reg_mirror_err_empty to null
                                } else if (clean.contains('/') || clean.contains('?') || clean.contains('#') ||
                                    clean.contains('@') || clean.contains('\\') || clean.any { it <= ' ' }
                                ) {
                                    mirrorErrorRes = R.string.reg_mirror_err_invalid to null
                                } else if (clean in mirrorList) {
                                    mirrorErrorRes = R.string.reg_mirror_err_duplicate to clean
                                } else {
                                    val next = mirrorList + clean
                                    mirrorList = next
                                    mirrorInput = ""
                                    mirrorErrorRes = null
                                    onSaveMirrors(next)
                                }
                            },
                        ) { Text(stringResource(R.string.action_add), fontWeight = FontWeight.SemiBold) }
                    }
                    mirrorErrorRes?.let { (resId, arg) ->
                        val errText = if (arg != null) stringResource(resId, arg) else stringResource(resId)
                        Text(errText, style = MaterialTheme.typography.bodySmall, color = cs.error)
                    }
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.reg_creds_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.reg_creds_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (creds.isEmpty()) {
                        Text(stringResource(R.string.reg_creds_empty), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    } else {
                        creds.forEach { c ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(c.hostPort, color = cs.onSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                    Text(stringResource(R.string.reg_cred_user_prefix, c.username), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                }
                                OutlinedButton(
                                    modifier = Modifier.testTag("cred_remove_${c.hostPort}"),
                                    onClick = { pendingDeleteCred = c.hostPort },
                                    shape = btnShape,
                                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text(stringResource(R.string.action_remove), color = cs.error, fontSize = 11.sp) }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = credHost,
                        onValueChange = { credHost = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = btnShape,
                        label = { Text(stringResource(R.string.reg_cred_host_label)) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = credUser,
                        onValueChange = { credUser = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = btnShape,
                        label = { Text(stringResource(R.string.reg_cred_user_label)) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = credPass,
                        onValueChange = { credPass = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = btnShape,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text(stringResource(R.string.reg_cred_pass_label)) },
                        colors = aegisTextFieldColors(),
                    )
                    credErrorRes?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = cs.error) }
                    Button(
                        shape = btnShape,
                        onClick = {
                            if (credHost.isBlank() || credUser.isBlank() || credPass.isEmpty()) {
                                credErrorRes = R.string.reg_cred_err_required
                            } else {
                                credErrorRes = null
                                onSaveCred(credHost.trim(), credUser.trim(), credPass)
                                credHost = ""
                                credUser = ""
                                credPass = ""
                            }
                        },
                    ) { Text(stringResource(R.string.reg_cred_save_btn), fontWeight = FontWeight.SemiBold) }
                }
            }

            GroupedSettingsCard(
                modifier = Modifier.testTag("settings_legacy_proxy_card"),
                title = stringResource(R.string.settings_legacy_proxy_title),
            ) {
                val segColors = aegisSegmentedButtonColors()
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (transparentNetActive) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("settings_legacy_proxy_not_needed"),
                            shape = btnShape,
                            color = cs.surfaceContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.settings_legacy_proxy_not_needed),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.settings_vpn_mode_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                    )
                    SettingsSegmentedRow(
                        options = listOf(
                            Triple("auto", stringResource(R.string.settings_vpn_auto), "settings_vpn_auto"),
                            Triple("on", stringResource(R.string.settings_vpn_on), "settings_vpn_on"),
                            Triple("off", stringResource(R.string.settings_vpn_off), "settings_vpn_off"),
                        ),
                        selectedValue = vpnProxyMode,
                        colors = segColors,
                        onSelect = onSetVpnProxyMode,
                    )
                    Text(
                        text = stringResource(R.string.settings_vpn_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
