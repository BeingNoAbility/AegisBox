package io.github.beingnoability.aegisbox.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import io.github.beingnoability.aegisbox.ui.theme.tabular
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegistrySettingsScreen(
    mirrors: List<String>,
    creds: List<RegistryCredSummary>,
    onBack: () -> Unit,
    onSaveMirrors: (List<String>) -> Unit,
    onSaveCred: (String, String, String) -> Unit,
    onDeleteCred: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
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
                title = { SingleLineTitle(stringResource(R.string.settings_registries_title)) },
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
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            GroupedSettingsCard(title = stringResource(R.string.reg_mirrors_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.reg_mirrors_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("docker.1ms.run", "docker.m.daocloud.io").forEach { preset ->
                            FilledTonalButton(
                                onClick = {
                                    if (preset !in mirrorList) {
                                        val next = mirrorList + preset
                                        mirrorList = next
                                        onSaveMirrors(next)
                                    }
                                },
                                shape = btnShape,
                                colors = tonalColors,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text("+ $preset", fontSize = 11.sp) }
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
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemDiagnosticsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onRunSelfTest: (Int) -> Unit,
    onLaunch3dGpuDemo: (Int) -> Unit,
    onTestAudioBridge: (Int) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val runningId = state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    var showDevSmoke by remember { mutableStateOf(false) }
    var showRawJson by remember { mutableStateOf(false) }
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
                title = { SingleLineTitle(stringResource(R.string.settings_diagnostics_title)) },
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
            GroupedSettingsCard(title = stringResource(R.string.diag_capabilities_title)) {
                val probe = state.probeJson
                if (probe == null) {
                    Text(
                        stringResource(R.string.diag_connect_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(AegisSpacing.lg),
                    )
                } else {
                    CapabilityChecklist(probe = probe, netRelayActive = state.netRelayActive)
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.diag_selftest_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { runningId?.let(onRunSelfTest) },
                        enabled = runningId != null,
                        shape = btnShape,
                    ) {
                        Text(
                            if (runningId != null) "${stringResource(R.string.diag_selftest_run)} (#$runningId)"
                            else stringResource(R.string.diag_start_linux_first),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (state.selfTestLog.isNotBlank()) {
                        Text(
                            text = state.selfTestLog,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(semantic.terminalCanvas, RoundedCornerShape(AegisRadius.control))
                                .padding(12.dp),
                            color = semantic.terminalInk,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_dev_smoke_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    FilledTonalButton(
                        onClick = { showDevSmoke = !showDevSmoke },
                        shape = btnShape,
                        colors = tonalColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(stringResource(if (showDevSmoke) R.string.action_hide else R.string.action_show), fontSize = 11.sp) }
                }
                if (showDevSmoke) {
                    SettingsHairlineDivider()
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(AegisSpacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { runningId?.let(onLaunch3dGpuDemo) },
                            enabled = runningId != null,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.diag_smoke_gpu)) }
                        FilledTonalButton(
                            onClick = { runningId?.let(onTestAudioBridge) },
                            enabled = runningId != null,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.diag_smoke_audio)) }
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_raw_json_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.probeJson != null) {
                            FilledTonalButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Kernel Probe", state.probeJson.toString(2)))
                                },
                                shape = btnShape,
                                colors = tonalColors,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) { Text(stringResource(R.string.action_copy), fontSize = 11.sp) }
                        }
                        FilledTonalButton(
                            onClick = { showRawJson = !showRawJson },
                            shape = btnShape,
                            colors = tonalColors,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) { Text(stringResource(if (showRawJson) R.string.action_hide else R.string.action_show), fontSize = 11.sp) }
                    }
                }
                if (showRawJson && state.probeJson != null) {
                    SettingsHairlineDivider()
                    Text(
                        text = state.probeJson.toString(2),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AegisSpacing.lg)
                            .background(semantic.terminalCanvas, RoundedCornerShape(AegisRadius.control))
                            .padding(12.dp),
                        color = semantic.terminalInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CapabilityChecklist(probe: JSONObject, netRelayActive: Boolean) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val selinuxEnforcing = probe.optBoolean("selinux_enforcing", false)
    val pageKb = probe.optLong("page_size", 4096L) / 1024L
    val tier = probe.optString("security_tier", "L1")
    val kernel = probe.optString("kernel_release", stringResource(R.string.diag_val_unknown))
    val hasTun = probe.optBoolean("has_netns_tun", false)
    val hasUts = probe.optBoolean("has_uts_ns", false)
    val hasPidNs = probe.optBoolean("has_pid_ns", false)
    val hasResize2fs = probe.optBoolean("has_resize2fs", false)
    val reserveBytes = probe.optLong("data_reserve_bytes", 0L).takeIf { it > 0L }
        ?: DiskStorageStats.hostReserveBytes(probe.optLong("data_total_bytes", 0L))
    val selinuxLabel = stringResource(if (selinuxEnforcing) R.string.diag_val_enforcing else R.string.diag_val_permissive)

    // Single-line Protection Tier header
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color = if (selinuxEnforcing) semantic.statusRunning else semantic.statusDanger, size = 7.dp)
        Text(
            text = stringResource(R.string.diag_tier_header, tier, selinuxLabel),
            style = MaterialTheme.typography.titleSmall.tabular(),
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }

    val rows = listOf(
        stringResource(R.string.diag_cap_kernel) to kernel,
        stringResource(R.string.diag_cap_page_size) to "$pageKb KB",
        stringResource(R.string.diag_cap_selinux) to selinuxLabel,
        stringResource(R.string.diag_cap_tier) to tier,
        stringResource(R.string.diag_cap_tunnel) to stringResource(
            if (hasTun && netRelayActive) R.string.diag_val_tunnel_direct else R.string.diag_val_tunnel_proxy,
        ),
        stringResource(R.string.diag_cap_uts) to stringResource(if (hasUts) R.string.diag_val_supported else R.string.diag_val_unavailable),
        stringResource(R.string.diag_cap_pid_ns) to stringResource(if (hasPidNs) R.string.diag_val_supported else R.string.diag_val_host_filtered),
        stringResource(R.string.diag_cap_storage_guard) to stringResource(
            R.string.diag_val_storage_guard,
            DiskStorageStats.formatBytes(reserveBytes),
            stringResource(if (hasResize2fs) R.string.diag_val_supported else R.string.diag_val_unavailable),
        ),
    )
    rows.forEach { (label, value) ->
        SettingsHairlineDivider()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium.tabular(),
                color = cs.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
