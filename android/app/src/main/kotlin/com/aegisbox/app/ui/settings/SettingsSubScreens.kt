package com.aegisbox.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.RegistryCredSummary
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors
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
    var mirrorList by remember(mirrors) { mutableStateOf(mirrors) }
    var mirrorInput by remember { mutableStateOf("") }
    var mirrorError by remember { mutableStateOf<String?>(null) }
    var credHost by remember { mutableStateOf("") }
    var credUser by remember { mutableStateOf("") }
    var credPass by remember { mutableStateOf("") }
    var credError by remember { mutableStateOf<String?>(null) }
    var pendingDeleteCred by remember { mutableStateOf<String?>(null) }

    pendingDeleteCred?.let { host ->
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_cred_title),
            message = stringResource(R.string.confirm_delete_cred_body, host),
            confirmLabel = stringResource(R.string.action_remove),
            onConfirm = {
                pendingDeleteCred = null
                onDeleteCred(host)
            },
            onDismiss = { pendingDeleteCred = null },
            testTagPrefix = "delete_cred_$host",
        )
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_registries_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = AegisColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AegisCard {
                SectionHeader("Docker Hub HTTPS Mirrors", mirrorList.size)
                Text(
                    "Used in failover order for public Docker Hub pulls. Private credentials are never sent to mirrors.",
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("docker.1ms.run", "docker.m.daocloud.io").forEach { preset ->
                        OutlinedButton(
                            onClick = {
                                if (preset !in mirrorList) {
                                    val next = mirrorList + preset
                                    mirrorList = next
                                    onSaveMirrors(next)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("+ $preset", color = AegisColors.Cyan, fontSize = 11.sp)
                        }
                    }
                }
                if (mirrorList.isEmpty()) {
                    Text("No mirrors configured (pulling directly from Docker Hub).", color = AegisColors.Muted, fontSize = 12.sp)
                } else {
                    mirrorList.forEach { m ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("https://$m", color = AegisColors.OnSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    val next = mirrorList.filterNot { it == m }
                                    mirrorList = next
                                    onSaveMirrors(next)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text(stringResource(R.string.action_remove), color = AegisColors.Red, fontSize = 11.sp) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = mirrorInput,
                        onValueChange = { mirrorInput = it; mirrorError = null },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Mirror hostname", fontSize = 12.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    Button(
                        onClick = {
                            val clean = mirrorInput.trim()
                                .removePrefix("https://")
                                .removePrefix("http://")
                                .trimEnd('/')
                                .lowercase()
                            if (clean.isEmpty()) {
                                mirrorError = "Enter a mirror hostname"
                            } else if (clean.contains('/') || clean.contains('?') || clean.contains('#') ||
                                clean.contains('@') || clean.contains('\\') || clean.any { it <= ' ' }
                            ) {
                                mirrorError = "Invalid mirror host (hostname[:port] only)"
                            } else if (clean in mirrorList) {
                                mirrorError = "Mirror '$clean' already added"
                            } else {
                                val next = mirrorList + clean
                                mirrorList = next
                                mirrorInput = ""
                                mirrorError = null
                                onSaveMirrors(next)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                    ) { Text("Add", fontWeight = FontWeight.Bold) }
                }
                mirrorError?.let { Text(it, color = AegisColors.Red, fontSize = 12.sp) }
            }

            AegisCard {
                SectionHeader("Encrypted Private Registry Logins", creds.size)
                Text(
                    "Encrypted using Android Keystore and scoped strictly to each exact host:port.",
                    color = AegisColors.Muted,
                    fontSize = 12.sp,
                )
                if (creds.isEmpty()) {
                    Text("No saved private registry credentials.", color = AegisColors.Muted, fontSize = 12.sp)
                } else {
                    creds.forEach { c ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(c.hostPort, color = AegisColors.OnSurface, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                Text("user: ${c.username}", color = AegisColors.Emerald, fontSize = 11.sp)
                            }
                            OutlinedButton(
                                modifier = Modifier.testTag("cred_remove_${c.hostPort}"),
                                onClick = { pendingDeleteCred = c.hostPort },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text(stringResource(R.string.action_remove), color = AegisColors.Red, fontSize = 11.sp) }
                        }
                    }
                }
                OutlinedTextField(
                    value = credHost,
                    onValueChange = { credHost = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Registry Host (e.g. ghcr.io)") },
                    colors = aegisTextFieldColors(),
                )
                OutlinedTextField(
                    value = credUser,
                    onValueChange = { credUser = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Username") },
                    colors = aegisTextFieldColors(),
                )
                OutlinedTextField(
                    value = credPass,
                    onValueChange = { credPass = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text("Password / Access Token") },
                    colors = aegisTextFieldColors(),
                )
                credError?.let { Text(it, color = AegisColors.Red, fontSize = 12.sp) }
                Button(
                    onClick = {
                        if (credHost.isBlank() || credUser.isBlank() || credPass.isEmpty()) {
                            credError = "Host, username, and token/password are required"
                        } else {
                            credError = null
                            onSaveCred(credHost.trim(), credUser.trim(), credPass)
                            credHost = ""
                            credUser = ""
                            credPass = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                ) { Text("Save Encrypted Login", fontWeight = FontWeight.Bold) }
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
    val context = LocalContext.current
    val runningId = state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    var showDevSmoke by remember { mutableStateOf(false) }
    var showRawJson by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_diagnostics_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = AegisColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AegisCard {
                SectionHeader(stringResource(R.string.diag_capabilities_title))
                val probe = state.probeJson
                if (probe == null) {
                    Text("Connect to background service to inspect device capabilities.", color = AegisColors.Muted, fontSize = 13.sp)
                } else {
                    CapabilityChecklist(probe = probe, netRelayActive = state.netRelayActive)
                }
            }

            AegisCard {
                SectionHeader(stringResource(R.string.diag_selftest_title))
                Button(
                    onClick = { runningId?.let(onRunSelfTest) },
                    enabled = runningId != null,
                    colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                ) {
                    Text(
                        if (runningId != null) "${stringResource(R.string.diag_selftest_run)} (#$runningId)"
                        else "Start a Linux host first",
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (state.selfTestLog.isNotBlank()) {
                    Text(
                        text = state.selfTestLog,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AegisColors.TerminalBg, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        color = Color(0xFFD1FAE5),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                    )
                }
            }

            AegisCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_dev_smoke_title), color = AegisColors.OnSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    OutlinedButton(
                        onClick = { showDevSmoke = !showDevSmoke },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(if (showDevSmoke) "Hide" else "Show", fontSize = 11.sp) }
                }
                if (showDevSmoke) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { runningId?.let(onLaunch3dGpuDemo) },
                            enabled = runningId != null,
                        ) { Text(stringResource(R.string.diag_smoke_gpu), color = AegisColors.Cyan) }
                        OutlinedButton(
                            onClick = { runningId?.let(onTestAudioBridge) },
                            enabled = runningId != null,
                        ) { Text(stringResource(R.string.diag_smoke_audio), color = AegisColors.Emerald) }
                    }
                }
            }

            AegisCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_raw_json_title), color = AegisColors.OnSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.probeJson != null) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Kernel Probe", state.probeJson.toString(2)))
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) { Text(stringResource(R.string.action_copy), color = AegisColors.Cyan, fontSize = 11.sp) }
                        }
                        OutlinedButton(
                            onClick = { showRawJson = !showRawJson },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) { Text(if (showRawJson) "Hide" else "Show", fontSize = 11.sp) }
                    }
                }
                if (showRawJson && state.probeJson != null) {
                    Text(
                        text = state.probeJson.toString(2),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AegisColors.TerminalBg, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        color = Color(0xFFBAE6FD),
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
    val selinuxEnforcing = probe.optBoolean("selinux_enforcing", false)
    val pageKb = probe.optLong("page_size", 4096L) / 1024L
    val tier = probe.optString("security_tier", "L1")
    val kernel = probe.optString("kernel_release", "Unknown")
    val hasTun = probe.optBoolean("has_netns_tun", false)
    val hasUts = probe.optBoolean("has_uts_ns", false)
    val hasPidNs = probe.optBoolean("has_pid_ns", false)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckRow("Kernel Release", kernel, AegisColors.Cyan)
        CheckRow("Memory Page Size", "${pageKb} KB", AegisColors.Cyan)
        CheckRow("SELinux Mode", if (selinuxEnforcing) "Enforcing" else "Permissive", if (selinuxEnforcing) AegisColors.Emerald else AegisColors.Red)
        CheckRow("Isolation Level", tier, AegisColors.Emerald)
        CheckRow(
            "Container Tunnel",
            if (hasTun && netRelayActive) "Direct Tunnel Active" else "HTTP Proxy Fallback",
            if (hasTun && netRelayActive) AegisColors.Emerald else AegisColors.Amber,
        )
        CheckRow("Hostname Isolation", if (hasUts) "Supported" else "Unavailable", if (hasUts) AegisColors.Emerald else AegisColors.Muted)
        CheckRow("PID Namespace", if (hasPidNs) "Supported" else "Host-Filtered", if (hasPidNs) AegisColors.Emerald else AegisColors.Muted)
    }
}

@Composable
private fun CheckRow(label: String, value: String, accent: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = AegisColors.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        StatusPill(text = value, color = accent)
    }
}
