package com.aegisbox.app.ui.oci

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.DangerConfirmDialog
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OciContainerFormScreen(
    image: OciImageRecord?,
    existing: OciContainerConfig?,
    existingSecrets: Map<String, String>,
    secretsLoadError: String?,
    volumes: List<OciVolumeConfig>,
    allImages: List<OciImageRecord>,
    daemonConnected: Boolean,
    onBack: () -> Unit,
    onCreateAndRun: (OciContainerFormResult) -> Unit,
    onSaveEdit: (OciContainerConfig, Map<String, String>, Boolean) -> Unit,
    onRecreateRootfs: (OciContainerConfig, OciImageRecord, Boolean) -> Unit,
) {
    val isEdit = existing != null
    val initialName = remember(image?.id, existing?.id) {
        existing?.name ?: image!!.reference.substringBefore(':').substringAfterLast('/').replace(Regex("[^a-zA-Z0-9._-]"), "-")
    }
    val initialPorts = remember(image?.id, existing?.id) {
        if (existing != null) {
            existing.ports.map { PortRowDraft(it.hostPort.toString(), it.containerPort.toString(), it.protocol, it.bindLan) }
        } else {
            image!!.exposedPorts.take(2).map { p ->
                PortRowDraft((if (p < 1024) 18000 + p else p).toString(), p.toString(), "tcp", false)
            }
        }
    }
    val initialEnvRows = remember(image?.id, existing?.id, existingSecrets) {
        val basePlain = existing?.env ?: image?.env.orEmpty()
        buildList {
            for (entry in basePlain) {
                val eq = entry.indexOf('=')
                if (eq > 0) {
                    val k = entry.substring(0, eq)
                    if (k !in existingSecrets) add(EnvRowDraft(k, entry.substring(eq + 1), false))
                }
            }
            for ((sk, sv) in existingSecrets) add(EnvRowDraft(sk, sv, true))
        }
    }

    var name by remember { mutableStateOf(initialName) }
    var networkMode by remember { mutableStateOf(existing?.networkMode ?: "isolated_net_ns") }
    var portRows by remember { mutableStateOf(initialPorts) }
    var lanRiskAcknowledged by remember { mutableStateOf(false) }
    var volMounts by remember { mutableStateOf(existing?.volumes ?: emptyList()) }
    var envRows by remember { mutableStateOf(initialEnvRows) }
    var newEnvKey by remember { mutableStateOf("") }
    var newEnvVal by remember { mutableStateOf("") }
    var newEnvSecret by remember { mutableStateOf(false) }
    var sizeGb by remember { mutableIntStateOf(existing?.sizeGb ?: 2) }
    var memoryLimitMb by remember { mutableIntStateOf(existing?.memoryLimitMb ?: 512) }
    var powerProfile by remember { mutableStateOf(existing?.powerProfile ?: "server") }
    var restartPolicy by remember { mutableStateOf(existing?.restartPolicy ?: "no") }
    var showAdvanced by remember { mutableStateOf(false) }
    var workingDir by remember { mutableStateOf(existing?.workingDir ?: image?.workingDir.orEmpty()) }
    var userStr by remember { mutableStateOf(existing?.user ?: image?.user.orEmpty()) }
    var entrypointStr by remember { mutableStateOf(if (existing != null) formatPosixArgv(existing.entrypoint) else "") }
    var entrypointEdited by remember { mutableStateOf(false) }
    var cmdStr by remember { mutableStateOf(if (existing != null) formatPosixArgv(existing.cmd) else "") }
    var cmdEdited by remember { mutableStateOf(false) }
    var keepCustomCmdOnRecreate by remember { mutableStateOf(false) }
    var pendingRecreateImage by remember { mutableStateOf<OciImageRecord?>(null) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val hasLanPort = networkMode == "isolated_net_ns" && portRows.any { it.bindLan }
    val lanGateSatisfied = !hasLanPort || lanRiskAcknowledged

    fun buildValidated(): OciContainerFormResult? =
        validateOciContainerForm(
            existing = existing,
            secretsLoadError = secretsLoadError,
            initialName = initialName,
            name = name,
            networkMode = networkMode,
            portRows = portRows,
            volMounts = volMounts,
            envRows = envRows,
            newEnvKey = newEnvKey,
            newEnvVal = newEnvVal,
            newEnvSecret = newEnvSecret,
            workingDir = workingDir,
            userStr = userStr,
            entrypointStr = entrypointStr,
            entrypointEdited = entrypointEdited,
            cmdStr = cmdStr,
            cmdEdited = cmdEdited,
            memoryLimitMb = memoryLimitMb,
            powerProfile = powerProfile,
            restartPolicy = restartPolicy,
            sizeGb = sizeGb,
        ).fold(
            onSuccess = { validationError = null; it },
            onFailure = { validationError = it.message; null },
        )

    pendingRecreateImage?.let { targetImg ->
        if (existing != null) {
            DangerConfirmDialog(
                title = stringResource(R.string.confirm_recreate_title),
                message = stringResource(R.string.confirm_recreate_body, existing.name, targetImg.reference),
                confirmLabel = stringResource(R.string.action_confirm),
                accentColor = AegisColors.Amber,
                onConfirm = {
                    pendingRecreateImage = null
                    onRecreateRootfs(existing, targetImg, keepCustomCmdOnRecreate)
                },
                onDismiss = { pendingRecreateImage = null },
                testTagPrefix = "confirm_recreate_${targetImg.id}",
            )
        }
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    SingleLineTitle(
                        if (existing != null) "${stringResource(R.string.oci_form_edit_title)}: ${existing.name}"
                        else "${stringResource(R.string.oci_form_create_title)}: ${image!!.reference}",
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = AegisColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AegisColors.Surface)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (existing == null) {
                    Button(
                        modifier = Modifier.fillMaxWidth().testTag("oci_form_submit_primary"),
                        enabled = daemonConnected && secretsLoadError == null && lanGateSatisfied,
                        onClick = { buildValidated()?.let(onCreateAndRun) },
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) { Text(stringResource(R.string.oci_form_create_run), fontWeight = FontWeight.Bold) }
                } else {
                    OutlinedButton(
                        modifier = Modifier.weight(1f).testTag("oci_form_submit_save"),
                        enabled = secretsLoadError == null && lanGateSatisfied,
                        onClick = { buildValidated()?.let { f -> onSaveEdit(applyFormToConfig(existing, f), f.secretEnv, false) } },
                    ) { Text(stringResource(R.string.action_save), color = AegisColors.Cyan) }
                    Button(
                        modifier = Modifier.weight(1f).testTag("oci_form_submit_primary"),
                        enabled = daemonConnected && secretsLoadError == null && lanGateSatisfied,
                        onClick = { buildValidated()?.let { f -> onSaveEdit(applyFormToConfig(existing, f), f.secretEnv, true) } },
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) { Text(stringResource(R.string.oci_form_save_restart), fontWeight = FontWeight.Bold) }
                }
            }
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
            if (secretsLoadError != null) {
                AegisCard(containerColor = AegisColors.DangerSurface, borderColor = AegisColors.Red) {
                    Text(
                        "Encrypted secrets could not be loaded ($secretsLoadError). Saving is disabled to prevent losing existing secrets.",
                        color = AegisColors.Red,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            AegisCard {
                SectionHeader("Basic & Network")
                if (!isEdit) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PresetBtn("Postgres") {
                            portRows = listOf(PortRowDraft("15432", "5432", "tcp", false))
                            if (envRows.none { it.key == "POSTGRES_PASSWORD" }) {
                                envRows = envRows + EnvRowDraft("POSTGRES_PASSWORD", generateStrongPresetPassword(), true)
                            }
                            memoryLimitMb = 1024; restartPolicy = "unless_stopped"
                        }
                        PresetBtn("Redis") {
                            portRows = listOf(PortRowDraft("16379", "6379", "tcp", false))
                            memoryLimitMb = 512; restartPolicy = "unless_stopped"
                        }
                        PresetBtn("Nginx") {
                            portRows = listOf(PortRowDraft("18080", "80", "tcp", false))
                            memoryLimitMb = 256; restartPolicy = "on_failure"
                        }
                        PresetBtn("MinIO") {
                            portRows = listOf(PortRowDraft("19000", "9000", "tcp", false), PortRowDraft("19001", "9001", "tcp", false))
                            if (envRows.none { it.key == "MINIO_ROOT_PASSWORD" }) {
                                envRows = envRows + EnvRowDraft("MINIO_ROOT_USER", "aegisadmin", false) +
                                    EnvRowDraft("MINIO_ROOT_PASSWORD", generateStrongPresetPassword(), true)
                            }
                            memoryLimitMb = 1024
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Container Name") },
                    colors = aegisTextFieldColors(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = networkMode == "isolated_net_ns", onClick = { networkMode = "isolated_net_ns" }, label = { Text("Isolated Network") })
                    FilterChip(selected = networkMode == "host_with_warning", onClick = { networkMode = "host_with_warning" }, label = { Text("Host Network ⚠") })
                }
                if (networkMode == "host_with_warning") {
                    Text("Host Network shares Android's loopback interface and local sockets.", color = AegisColors.Amber, fontSize = 12.sp)
                }
            }

            if (networkMode == "isolated_net_ns") {
                OciPortsSection(
                    portRows = portRows,
                    lanRiskAcknowledged = lanRiskAcknowledged,
                    onPortRowsChanged = { portRows = it },
                    onLanRiskAcknowledgedChanged = { lanRiskAcknowledged = it },
                )
            }

            if (volumes.isNotEmpty()) {
                OciVolumesSection(
                    volumes = volumes,
                    volMounts = volMounts,
                    onVolMountsChanged = { volMounts = it },
                )
            }

            OciEnvSecretsSection(
                envRows = envRows,
                newEnvKey = newEnvKey,
                newEnvVal = newEnvVal,
                newEnvSecret = newEnvSecret,
                onEnvRowsChanged = { envRows = it },
                onNewEnvKeyChanged = { newEnvKey = it },
                onNewEnvValChanged = { newEnvVal = it },
                onNewEnvSecretChanged = { newEnvSecret = it },
            )

            AegisCard {
                SectionHeader("Resources, Restart & Command")
                if (!isEdit) {
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1, 2, 4, 8, 16).forEach { gb ->
                            FilterChip(selected = sizeGb == gb, onClick = { sizeGb = gb }, label = { Text("Disk ${gb}G", fontSize = 11.sp) })
                        }
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(256 to "256M", 512 to "512M", 1024 to "1G", 2048 to "2G", 4096 to "4G", 0 to "Auto").forEach { (mb, lbl) ->
                        FilterChip(selected = memoryLimitMb == mb, onClick = { memoryLimitMb = mb }, label = { Text("RAM $lbl", fontSize = 11.sp) })
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("server" to "Server", "balanced" to "Balanced", "performance" to "Performance").forEach { (p, lbl) ->
                        FilterChip(selected = powerProfile == p, onClick = { powerProfile = p }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("no" to "No Restart", "on_failure" to "On Failure", "unless_stopped" to "Unless Stopped").forEach { (rp, lbl) ->
                        FilterChip(selected = restartPolicy == rp, onClick = { restartPolicy = rp }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                OutlinedButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "Hide Advanced Command & User" else "Advanced (Workdir / User / Command)")
                }
                if (showAdvanced) {
                    OutlinedTextField(value = workingDir, onValueChange = { workingDir = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Working Directory") }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = userStr, onValueChange = { userStr = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("User (e.g. nginx or 1000:1000)") }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = entrypointStr, onValueChange = { entrypointStr = it; entrypointEdited = true }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Entrypoint (optional)") }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = cmdStr, onValueChange = { cmdStr = it; cmdEdited = true }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Command Override (optional)") }, colors = aegisTextFieldColors())
                }
            }

            if (existing != null && allImages.isNotEmpty()) {
                AegisCard(borderColor = AegisColors.Amber.copy(alpha = 0.5f)) {
                    SectionHeader("Upgrade / Recreate Rootfs")
                    Text("Rebuilds the container root filesystem from a selected image while preserving Named Volumes and encrypted secrets.", color = AegisColors.Muted, fontSize = 12.sp)
                    FilterChip(
                        selected = keepCustomCmdOnRecreate,
                        onClick = { keepCustomCmdOnRecreate = !keepCustomCmdOnRecreate },
                        label = { Text(if (keepCustomCmdOnRecreate) "Keep Custom Command" else "Use Image Default Command", fontSize = 12.sp) },
                    )
                    HorizontalDivider(color = AegisColors.Border)
                    allImages.forEach { img ->
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth().testTag("oci_recreate_img_${img.id}"),
                            enabled = daemonConnected,
                            onClick = { pendingRecreateImage = img },
                        ) { Text("Rebuild from ${img.reference}", color = AegisColors.Amber, fontSize = 12.sp) }
                    }
                }
            }

            validationError?.let { err ->
                Text(err, color = AegisColors.Red, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PresetBtn(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        Text(label, color = AegisColors.Cyan, fontSize = 12.sp)
    }
}

private fun applyFormToConfig(existing: OciContainerConfig, f: OciContainerFormResult): OciContainerConfig =
    existing.copy(
        name = f.name,
        networkMode = f.networkMode,
        ports = f.ports,
        volumes = f.volumes,
        env = f.plainEnv,
        workingDir = f.workingDir,
        user = f.user,
        entrypoint = f.entrypointOverride ?: existing.entrypoint,
        cmd = f.cmdOverride,
        memoryLimitMb = f.memoryLimitMb,
        powerProfile = f.powerProfile,
        restartPolicy = f.restartPolicy,
        secretEnvKeys = f.secretEnv.keys.toList(),
    )
