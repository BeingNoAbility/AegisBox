package io.github.beingnoability.aegisbox.ui.oci

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.ui.UiText
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.DiskCapacitySelector
import io.github.beingnoability.aegisbox.ui.components.SectionHeader
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors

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
    hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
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
    var sizeGb by remember(existing?.sizeGb, hostStorage.defaultOciRootfsGb) {
        mutableIntStateOf(existing?.sizeGb ?: hostStorage.defaultOciRootfsGb)
    }
    var diskSizeValid by remember { mutableStateOf(true) }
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
    var validationError by remember { mutableStateOf<UiText?>(null) }

    LaunchedEffect(
        name,
        networkMode,
        portRows,
        volMounts,
        envRows,
        newEnvKey,
        newEnvVal,
        workingDir,
        userStr,
        entrypointStr,
        cmdStr,
    ) {
        validationError = null
    }

    val hasLanPort = networkMode == "isolated_net_ns" && portRows.any { it.bindLan }
    val lanGateSatisfied = !hasLanPort || lanRiskAcknowledged
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    fun buildValidated(): OciContainerFormResult? =
        when (
            val res = validateOciContainerForm(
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
            )
        ) {
            is OciFormValidationResult.Valid -> {
                validationError = null
                res.value
            }
            is OciFormValidationResult.Invalid -> {
                validationError = res.error
                null
            }
        }

    pendingRecreateImage?.let { targetImg ->
        if (existing != null) {
            DangerConfirmDialog(
                title = stringResource(R.string.confirm_recreate_title),
                message = stringResource(R.string.confirm_recreate_body, existing.name, targetImg.reference),
                confirmLabel = stringResource(R.string.action_confirm),
                accentColor = semantic.statusPaused,
                onConfirm = { pendingRecreateImage = null; onRecreateRootfs(existing, targetImg, keepCustomCmdOnRecreate) },
                onDismiss = { pendingRecreateImage = null },
                testTagPrefix = "confirm_recreate_${targetImg.id}",
            )
        }
    }

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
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
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainerLow)
                    .navigationBarsPadding(),
            ) {
                validationError?.let { err ->
                    Text(
                        text = err.asString(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = AegisSpacing.lg, end = AegisSpacing.lg, top = 10.dp)
                            .background(cs.errorContainer, RoundedCornerShape(AegisRadius.control))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("oci_form_validation_error"),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onErrorContainer,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AegisSpacing.lg, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (existing == null) {
                        Button(
                            modifier = Modifier.fillMaxWidth().testTag("oci_form_submit_primary"),
                            enabled = daemonConnected && secretsLoadError == null && lanGateSatisfied && diskSizeValid,
                            shape = btnShape,
                            onClick = { buildValidated()?.let(onCreateAndRun) },
                        ) { Text(stringResource(R.string.oci_form_create_run), fontWeight = FontWeight.SemiBold) }
                    } else {
                        FilledTonalButton(
                            modifier = Modifier.weight(1f).testTag("oci_form_submit_save"),
                            enabled = secretsLoadError == null && lanGateSatisfied,
                            shape = btnShape,
                            colors = tonalColors,
                            onClick = { buildValidated()?.let { f -> onSaveEdit(applyFormToConfig(existing, f), f.secretEnv, false) } },
                        ) { Text(stringResource(R.string.action_save)) }
                        Button(
                            modifier = Modifier.weight(1f).testTag("oci_form_submit_primary"),
                            enabled = daemonConnected && secretsLoadError == null && lanGateSatisfied,
                            shape = btnShape,
                            onClick = { buildValidated()?.let { f -> onSaveEdit(applyFormToConfig(existing, f), f.secretEnv, true) } },
                        ) { Text(stringResource(R.string.oci_form_save_restart), fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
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
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.md),
        ) {
            if (secretsLoadError != null) {
                AegisCard(containerColor = cs.errorContainer) {
                    Text(
                        stringResource(R.string.oci_form_secrets_err, secretsLoadError),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onErrorContainer,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            AegisCard {
                SectionHeader(stringResource(R.string.oci_form_basic_network))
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
                    shape = btnShape,
                    label = { Text(stringResource(R.string.oci_form_container_name)) },
                    colors = aegisTextFieldColors(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = networkMode == "isolated_net_ns",
                        onClick = { networkMode = "isolated_net_ns" },
                        label = { Text(stringResource(R.string.oci_net_isolated)) },
                    )
                    FilterChip(
                        selected = networkMode == "host_with_warning",
                        onClick = { networkMode = "host_with_warning" },
                        label = { Text(stringResource(R.string.oci_net_host_warn)) },
                    )
                }
                if (networkMode == "host_with_warning") {
                    Text(stringResource(R.string.oci_form_host_net_hint), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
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
                OciVolumesSection(volumes = volumes, volMounts = volMounts, onVolMountsChanged = { volMounts = it })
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
                SectionHeader(stringResource(R.string.oci_form_resources_title))
                if (!isEdit) {
                    DiskCapacitySelector(
                        sizeGb = sizeGb,
                        minGb = DiskStorageStats.OCI_ROOTFS_MIN_GB,
                        safeMaxGb = hostStorage.safeMaxOciRootfsGb,
                        hostAvailBytes = hostStorage.availBytes,
                        presets = listOf(2, 4, 8, 16),
                        onSelectGb = { sizeGb = it },
                        showReassurance = false,
                        testTagPrefix = "oci_ct_disk",
                        onValidityChanged = { diskSizeValid = it },
                    )
                }
                val autoMemLabel = stringResource(R.string.oci_mem_auto)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(256 to "256M", 512 to "512M", 1024 to "1G", 2048 to "2G", 4096 to "4G", 0 to autoMemLabel).forEach { (mb, lbl) ->
                        FilterChip(
                            selected = memoryLimitMb == mb,
                            onClick = { memoryLimitMb = mb },
                            label = { Text(stringResource(R.string.oci_form_ram_chip, lbl), fontSize = 11.sp) },
                        )
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "server" to stringResource(R.string.detail_power_server),
                        "balanced" to stringResource(R.string.detail_power_balanced),
                        "performance" to stringResource(R.string.detail_power_performance),
                    ).forEach { (p, lbl) ->
                        FilterChip(selected = powerProfile == p, onClick = { powerProfile = p }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "no" to stringResource(R.string.oci_restart_no),
                        "on_failure" to stringResource(R.string.oci_restart_on_failure),
                        "unless_stopped" to stringResource(R.string.oci_restart_unless_stopped),
                    ).forEach { (rp, lbl) ->
                        FilterChip(selected = restartPolicy == rp, onClick = { restartPolicy = rp }, label = { Text(lbl, fontSize = 11.sp) })
                    }
                }
                FilledTonalButton(onClick = { showAdvanced = !showAdvanced }, shape = btnShape, colors = tonalColors) {
                    Text(stringResource(if (showAdvanced) R.string.oci_form_advanced_hide else R.string.oci_form_advanced_show))
                }
                if (showAdvanced) {
                    OutlinedTextField(value = workingDir, onValueChange = { workingDir = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = btnShape, label = { Text(stringResource(R.string.oci_form_workdir_label)) }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = userStr, onValueChange = { userStr = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = btnShape, label = { Text(stringResource(R.string.oci_form_user_label)) }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = entrypointStr, onValueChange = { entrypointStr = it; entrypointEdited = true }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = btnShape, label = { Text(stringResource(R.string.oci_form_entrypoint_label)) }, colors = aegisTextFieldColors())
                    OutlinedTextField(value = cmdStr, onValueChange = { cmdStr = it; cmdEdited = true }, modifier = Modifier.fillMaxWidth(), singleLine = true, shape = btnShape, label = { Text(stringResource(R.string.oci_form_cmd_label)) }, colors = aegisTextFieldColors())
                }
            }

            if (existing != null && allImages.isNotEmpty()) {
                AegisCard {
                    SectionHeader(stringResource(R.string.oci_form_recreate_title))
                    Text(stringResource(R.string.oci_form_recreate_desc), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    FilterChip(
                        selected = keepCustomCmdOnRecreate,
                        onClick = { keepCustomCmdOnRecreate = !keepCustomCmdOnRecreate },
                        label = {
                            Text(
                                stringResource(if (keepCustomCmdOnRecreate) R.string.oci_form_keep_cmd else R.string.oci_form_default_cmd),
                                fontSize = 12.sp,
                            )
                        },
                    )
                    HorizontalDivider(color = cs.outlineVariant)
                    allImages.forEach { img ->
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth().testTag("oci_recreate_img_${img.id}"),
                            enabled = daemonConnected,
                            shape = btnShape,
                            border = BorderStroke(1.dp, cs.outline),
                            onClick = { pendingRecreateImage = img },
                        ) { Text(stringResource(R.string.oci_form_rebuild_from, img.reference), color = cs.onSurface, fontSize = 12.sp) }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PresetBtn(label: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(AegisRadius.control),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = cs.secondaryContainer,
            contentColor = cs.onSecondaryContainer,
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) { Text(label, fontSize = 12.sp) }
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
