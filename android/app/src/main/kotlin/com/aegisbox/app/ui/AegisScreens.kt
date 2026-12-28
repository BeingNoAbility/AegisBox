package com.aegisbox.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.NativeDisplayBridge
import com.aegisbox.app.core.OciComposeParser
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.core.OciSecretStore
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.core.OciVolumeMountConfig
import com.aegisbox.app.core.RegistryCredSummary
import com.aegisbox.app.core.VaultManager
import kotlinx.coroutines.delay
import java.security.SecureRandom

private val BgDark = Color(0xFF0B0F14)
private val CardDark = Color(0xFF131A24)
private val TerminalBg = Color(0xFF06090D)
private val Emerald = Color(0xFF10B981)
private val CyanAccent = Color(0xFF38BDF8)
private val Amber = Color(0xFFF59E0B)
private val Crimson = Color(0xFFEF4444)
private val TextPrimary = Color(0xFFE5EDF5)
private val TextSecondary = Color(0xFF94A3B8)

private val AegisColorScheme = darkColorScheme(
    primary = Emerald,
    secondary = CyanAccent,
    tertiary = Amber,
    error = Crimson,
    background = BgDark,
    surface = CardDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AegisBoxRoot(vm: AegisViewModel) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    var exchangeTargetInstId by remember { mutableStateOf<Int?>(null) }
    var backupExportTarget by remember { mutableStateOf<InstanceConfig?>(null) }
    var showDeployDialog by remember { mutableStateOf(false) }
    var showPullOciDialog by remember { mutableStateOf(false) }
    var showDeployComposeDialog by remember { mutableStateOf(false) }
    var composeYamlDraft by remember { mutableStateOf("") }
    var showRegistrySettingsDialog by remember { mutableStateOf(false) }
    var showCreateVolDialog by remember { mutableStateOf(false) }
    var runOciImageTarget by remember { mutableStateOf<OciImageRecord?>(null) }
    var editOciContainerTarget by remember { mutableStateOf<OciContainerConfig?>(null) }
    var logExportContainerId by remember { mutableStateOf<Int?>(null) }
    var confirmOciCtlTarget by remember { mutableStateOf<InstanceConfig?>(null) }

    val safTarPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importSafTarball(uri)
    }

    val safExchangePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val id = exchangeTargetInstId
        if (uri != null && id != null) vm.sendSafFileToExchange(id, uri)
    }

    val safDriverPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importDriverOverlayViaSaf(uri)
    }

    val safExportAboxPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val cfg = backupExportTarget
        if (uri != null && cfg != null) vm.exportBackupViaSaf(cfg, uri)
    }

    val safImportAboxPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importBackupViaSaf(uri)
    }

    val safImportOciTarPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importOciArchiveViaSaf(uri)
    }

    val safImportComposeYamlPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.readComposeYamlViaSaf(uri) { text ->
                composeYamlDraft = text
                showDeployComposeDialog = true
            }
        }
    }

    val safExportOciLogPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val id = logExportContainerId
        if (uri != null && id != null) vm.exportOciLogsViaSaf(id, uri)
    }

    MaterialTheme(colorScheme = AegisColorScheme) {
    if (showDeployDialog) {
        DeployDistroDialog(
            onDismiss = { showDeployDialog = false },
            onDeploy = { distroId, name, sizeGb ->
                showDeployDialog = false
                vm.deployDistro(distroId, name, sizeGb)
            },
        )
    }

    if (showPullOciDialog) {
        PullOciImageDialog(
            onDismiss = { showPullOciDialog = false },
            onPull = { ref ->
                showPullOciDialog = false
                vm.pullOciImage(ref)
            },
        )
    }

    if (showCreateVolDialog) {
        CreateVolumeDialog(
            onDismiss = { showCreateVolDialog = false },
            onCreate = { name, sizeGb ->
                showCreateVolDialog = false
                vm.createNamedVolume(name, sizeGb)
            },
        )
    }

    if (showRegistrySettingsDialog) {
        OciRegistrySettingsDialog(
            mirrors = state.ociMirrors,
            creds = state.ociRegistryCreds,
            onDismiss = { showRegistrySettingsDialog = false },
            onSaveMirrors = { vm.saveOciMirrors(it) },
            onSaveCred = { h, u, p -> vm.saveRegistryCred(h, u, p) },
            onDeleteCred = { vm.deleteRegistryCred(it) },
        )
    }

    if (showDeployComposeDialog) {
        DeployComposeDialog(
            initialYaml = composeYamlDraft,
            daemonConnected = state.daemonConnected,
            onDismiss = { showDeployComposeDialog = false },
            onPickYamlFile = { safImportComposeYamlPicker.launch(arrayOf("*/*")) },
            onDeploy = { yaml ->
                composeYamlDraft = yaml
                showDeployComposeDialog = false
                vm.deployComposeStack(yaml)
            },
        )
    }

    confirmOciCtlTarget?.let { targetInst ->
        AlertDialog(
            onDismissRequest = { confirmOciCtlTarget = null },
            containerColor = CardDark,
            title = { Text("Enable OCI Control CLI?", color = Amber, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Enabling opt-in /run/aegis/host/oci-ctl.sock on '${targetInst.name}' lets processes inside this desktop Linux instance list, inspect (non-secret metadata), read logs, stop, and restart ALL running OCI containers using `/run/aegis/bin/aegis-oci` (authenticated via SO_PEERCRED + AEGIS_OCI_CTL_TOKEN).\n\nSecrets and arbitrary mounts remain strictly blocked.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = targetInst
                        confirmOciCtlTarget = null
                        vm.toggleInstanceOciCtl(target)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = BgDark),
                ) {
                    Text("Enable OCI CLI", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmOciCtlTarget = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
        )
    }

    runOciImageTarget?.let { targetImg ->
        OciContainerFormDialog(
            image = targetImg,
            existing = null,
            existingSecrets = emptyMap(),
            secretsLoadError = null,
            volumes = state.ociVolumes,
            allImages = state.ociImages,
            daemonConnected = state.daemonConnected,
            onDismiss = { runOciImageTarget = null },
            onCreateAndRun = { form ->
                runOciImageTarget = null
                vm.createAndRunOciContainer(
                    image = targetImg,
                    name = form.name,
                    networkMode = form.networkMode,
                    ports = form.ports,
                    volumes = form.volumes,
                    plainEnv = form.plainEnv,
                    secretEnv = form.secretEnv,
                    workingDir = form.workingDir,
                    user = form.user,
                    entrypointOverride = form.entrypointOverride,
                    cmdOverride = form.cmdOverride,
                    memoryLimitMb = form.memoryLimitMb,
                    powerProfile = form.powerProfile,
                    restartPolicy = form.restartPolicy,
                    sizeGb = form.sizeGb,
                )
            },
            onSaveEdit = { _, _, _ -> },
            onRecreateRootfs = { _, _, _ -> },
        )
    }

    editOciContainerTarget?.let { targetCt ->
        var secretsResult by remember(targetCt.id) { mutableStateOf<Result<Map<String, String>>?>(null) }
        LaunchedEffect(targetCt.id) {
            secretsResult = vm.loadOciContainerSecretsResult(targetCt.id)
        }
        val res = secretsResult
        if (res != null) {
            OciContainerFormDialog(
                image = null,
                existing = targetCt,
                existingSecrets = res.getOrDefault(emptyMap()),
                secretsLoadError = res.exceptionOrNull()?.message,
                volumes = state.ociVolumes,
                allImages = state.ociImages,
                daemonConnected = state.daemonConnected,
                onDismiss = { editOciContainerTarget = null },
                onCreateAndRun = { },
                onSaveEdit = { updated, secretEnv, restartNow ->
                    editOciContainerTarget = null
                    vm.updateOciContainer(updated, secretEnv, restartNow)
                },
                onRecreateRootfs = { cfg, newImg, keepCmd ->
                    editOciContainerTarget = null
                    vm.recreateOciContainerRootfs(cfg, newImg, keepCustomCmd = keepCmd, restartAfter = true)
                },
            )
        }
    }

    state.ociLogContainerId?.let { logId ->
        var autoRefresh by remember(logId) { mutableStateOf(true) }
        var filterQuery by remember(logId) { mutableStateOf("") }
        LaunchedEffect(logId, autoRefresh) {
            while (autoRefresh) {
                delay(2000L)
                vm.openOciLogs(logId)
            }
        }
        val displayedLogs = remember(state.ociLogText, filterQuery) {
            if (filterQuery.isBlank()) {
                state.ociLogText
            } else {
                state.ociLogText.lines()
                    .filter { it.contains(filterQuery, ignoreCase = true) }
                    .joinToString("\n")
                    .ifBlank { "(no lines matching '$filterQuery')" }
            }
        }
        AlertDialog(
            onDismissRequest = { vm.closeOciLogs() },
            containerColor = CardDark,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("OCI #$logId Logs", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    OutlinedButton(
                        onClick = { autoRefresh = !autoRefresh },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (autoRefresh) "Auto 2s: ON" else "Auto 2s: OFF",
                            fontSize = 10.sp,
                            color = if (autoRefresh) Emerald else TextSecondary,
                        )
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = filterQuery,
                        onValueChange = { filterQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Filter keyword", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp, max = 340.dp)
                            .background(TerminalBg, RoundedCornerShape(8.dp))
                            .padding(10.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = displayedLogs,
                            color = Color(0xFFD1FAE5),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("OCI Logs", displayedLogs))
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text("Copy", fontSize = 11.sp, color = CyanAccent)
                        }
                        OutlinedButton(
                            onClick = {
                                logExportContainerId = logId
                                safExportOciLogPicker.launch("oci_${logId}.log")
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text("Export .log", fontSize = 11.sp, color = Emerald)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.openOciLogs(logId) },
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                ) {
                    Text("Refresh", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.closeOciLogs() }) {
                    Text("Close", color = TextSecondary)
                }
            },
        )
    }

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = BgDark,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                "AegisBox",
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                fontSize = 19.sp
                            )
                            Text(
                                "Zero-Kernel-Invasion Hardened Linux & OCI Host · v1.2.0",
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = CardDark),
                    actions = {
                        StatusPill(
                            text = if (state.daemonConnected) "DAEMON ONLINE" else "OFFLINE",
                            color = if (state.daemonConnected) Emerald else Amber
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                )
            },
            bottomBar = {
                NavigationBar(containerColor = CardDark) {
                    NavigationBarItem(
                        selected = state.selectedTab == 0,
                        onClick = { vm.selectTab(0) },
                        icon = { Text("⬡", fontSize = 18.sp) },
                        label = { Text("Instances", fontSize = 11.sp) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 1,
                        onClick = { vm.selectTab(1) },
                        icon = { Text("▣", fontSize = 18.sp) },
                        label = { Text("Desktop", fontSize = 11.sp) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 2,
                        onClick = { vm.selectTab(2) },
                        icon = { Text(">_", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) },
                        label = { Text("Terminal", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 3,
                        onClick = { vm.selectTab(3) },
                        icon = { Text("⊞", fontSize = 18.sp) },
                        label = { Text("OCI", fontSize = 10.sp) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 4,
                        onClick = { vm.selectTab(4) },
                        icon = { Text("◈", fontSize = 18.sp) },
                        label = { Text("Diag", fontSize = 10.sp) }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (state.busy || state.x11Booting) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Emerald,
                        trackColor = CardDark
                    )
                }
                when (state.selectedTab) {
                    0 -> DashboardTab(
                        state = state,
                        onConnect = { vm.connectDaemon() },
                        onRefresh = { vm.refreshDaemonState() },
                        onCycleVpnProxy = { vm.cycleVpnProxyMode() },
                        onOpenDeployDistro = { showDeployDialog = true },
                        onQuickAlpine = { vm.quickDeployAlpine() },
                        onImportAbox = { safImportAboxPicker.launch(arrayOf("*/*")) },
                        onSafImport = { safTarPicker.launch(arrayOf("*/*")) },
                        onStart = { vm.startInstance(it) },
                        onStop = { vm.stopInstance(it) },
                        onToggleFreeze = { id, frozen -> vm.toggleFreeze(id, frozen) },
                        onTrim = { vm.trimInstance(it) },
                        onDelete = { vm.deleteInstance(it) },
                        onTerminal = { vm.attachTerminal(it) },
                        onDesktop = { vm.openDesktopTab(it) },
                        onCreateCheckpoint = { vm.createCheckpoint(it) },
                        onRollbackCheckpoint = { vm.rollbackCheckpoint(it) },
                        onCommitCheckpoint = { vm.commitCheckpoint(it) },
                        onCycleGpuMode = { vm.cycleInstanceGpuMode(it) },
                        onCycleDriverProfile = { vm.cycleInstanceDriverProfile(it) },
                        onCycleSudoPolicy = { vm.cycleInstanceSudoPolicy(it) },
                        onCyclePowerProfile = { vm.cycleInstancePowerProfile(it) },
                        onToggleAutoStart = { vm.toggleInstanceAutoStart(it) },
                        onToggleOciCtl = { cfg ->
                            if (!cfg.enableOciCtl) {
                                confirmOciCtlTarget = cfg
                            } else {
                                vm.toggleInstanceOciCtl(cfg)
                            }
                        },
                        onExportAbox = { cfg ->
                            backupExportTarget = cfg
                            safExportAboxPicker.launch("${cfg.name}.abox")
                        },
                        onCopySudoToken = { id -> vm.copySudoTokenToClipboard(context, id) },
                        onSendSafFile = { id ->
                            exchangeTargetInstId = id
                            safExchangePicker.launch(arrayOf("*/*"))
                        }
                    )
                    1 -> DesktopTab(vm = vm, state = state)
                    2 -> TerminalTab(
                        state = state,
                        onSend = { vm.sendTerminalBytes(it) },
                        onClear = { vm.clearTerminal() }
                    )
                    3 -> OciTab(
                        state = state,
                        onOpenPullDialog = { showPullOciDialog = true },
                        onOpenComposeDialog = { showDeployComposeDialog = true },
                        onOpenRegistrySettings = { showRegistrySettingsDialog = true },
                        onImportDockerSave = { safImportOciTarPicker.launch(arrayOf("*/*")) },
                        onOpenCreateVolume = { showCreateVolDialog = true },
                        onCancelComposeDeploy = { vm.cancelComposeDeploy() },
                        onStartPod = { vm.startPod(it) },
                        onStopPod = { vm.stopPod(it) },
                        onDeletePod = { vm.deletePod(it) },
                        onRunImage = { img -> runOciImageTarget = img },
                        onDeleteImage = { vm.deleteOciImage(it) },
                        onDeleteVolume = { vm.deleteNamedVolume(it) },
                        onStartContainer = { vm.startOciContainer(it) },
                        onStopContainer = { vm.stopOciContainer(it) },
                        onEditContainer = { ct -> editOciContainerTarget = ct },
                        onTrimContainer = { vm.trimOciContainer(it) },
                        onViewLogs = { vm.openOciLogs(it) },
                        onShell = { vm.attachTerminal(it) },
                        onDeleteContainer = { vm.deleteOciContainer(it) },
                    )
                    else -> DiagnosticsTab(
                        state = state,
                        onRunSelfTest = { id -> vm.runIsolationSelfCheck(id) },
                        onImportDriver = { safDriverPicker.launch(arrayOf("*/*")) },
                        onDeleteDriver = { vm.deleteDriverProfile(it) },
                        onCycleScreenOffFreeze = { vm.cycleScreenOffFreezeDelay() },
                        onToggleBootAutoStart = { vm.toggleBootAutoStartGlobal() },
                        onResetBootBreaker = { vm.resetBootCircuitBreaker() },
                        onTracelessUninstall = {
                            vm.prepareTracelessUninstall { delIntent ->
                                context.startActivity(delIntent)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun DeployDistroDialog(
    onDismiss: () -> Unit,
    onDeploy: (String, String, Int) -> Unit,
) {
    var selectedDistroId by remember { mutableStateOf("ubuntu_24_04") }
    val selectedSpec = VaultManager.DISTRO_CATALOG.first { it.id == selectedDistroId }
    var customName by remember(selectedDistroId) { mutableStateOf(selectedSpec.defaultInstanceName) }
    var sizeGb by remember { mutableIntStateOf(8) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("Deploy Official Linux Distro", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "All official rootfs tarballs are downloaded over HTTPS, SHA-256 verified, and extracted in-process into cross-4KB/16KB ext4 -b 4096.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
                VaultManager.DISTRO_CATALOG.forEach { spec ->
                    val active = spec.id == selectedDistroId
                    OutlinedButton(
                        onClick = { selectedDistroId = spec.id },
                        modifier = Modifier.fillMaxWidth(),
                        colors = if (active) ButtonDefaults.outlinedButtonColors(containerColor = Emerald.copy(alpha = 0.16f))
                        else ButtonDefaults.outlinedButtonColors(),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    spec.displayName,
                                    color = if (active) Emerald else TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    if (spec.page16kReady) "~${spec.approxSizeMb}MB · 16KB (ARM64)" else "~${spec.approxSizeMb}MB",
                                    color = if (spec.page16kReady) CyanAccent else TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                )
                            }
                            Text(spec.description, color = TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
                OutlinedTextField(
                    value = customName,
                    onValueChange = { customName = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Instance Name", fontSize = 12.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedLabelColor = Emerald,
                        unfocusedLabelColor = TextSecondary,
                        focusedBorderColor = Emerald,
                        unfocusedBorderColor = Color(0xFF334155),
                        cursorColor = Emerald,
                    ),
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sparse Disk:", color = TextSecondary, fontSize = 12.sp)
                    listOf(4, 8, 16, 32).forEach { gb ->
                        OutlinedButton(
                            onClick = { sizeGb = gb },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            colors = if (sizeGb == gb) ButtonDefaults.outlinedButtonColors(containerColor = CyanAccent.copy(alpha = 0.18f))
                            else ButtonDefaults.outlinedButtonColors(),
                        ) {
                            Text("${gb}GB", fontSize = 11.sp, color = if (sizeGb == gb) CyanAccent else TextSecondary)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onDeploy(selectedDistroId, customName, sizeGb) },
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
            ) {
                Text("Deploy", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        },
    )
}

@Composable
private fun DashboardTab(
    state: AegisUiState,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onCycleVpnProxy: () -> Unit,
    onOpenDeployDistro: () -> Unit,
    onQuickAlpine: () -> Unit,
    onImportAbox: () -> Unit,
    onSafImport: () -> Unit,
    onStart: (InstanceConfig) -> Unit,
    onStop: (Int) -> Unit,
    onToggleFreeze: (Int, Boolean) -> Unit,
    onTrim: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    onTerminal: (Int) -> Unit,
    onDesktop: (Int) -> Unit,
    onCreateCheckpoint: (InstanceConfig) -> Unit,
    onRollbackCheckpoint: (InstanceConfig) -> Unit,
    onCommitCheckpoint: (InstanceConfig) -> Unit,
    onCycleGpuMode: (InstanceConfig) -> Unit,
    onCycleDriverProfile: (InstanceConfig) -> Unit,
    onCycleSudoPolicy: (InstanceConfig) -> Unit,
    onCyclePowerProfile: (InstanceConfig) -> Unit,
    onToggleAutoStart: (InstanceConfig) -> Unit,
    onToggleOciCtl: (InstanceConfig) -> Unit,
    onExportAbox: (InstanceConfig) -> Unit,
    onCopySudoToken: (Int) -> Unit,
    onSendSafFile: (Int) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = state.statusBanner,
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    val probe = state.probeJson
                    if (probe != null) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatusPill(probe.optString("security_tier", "L1"), CyanAccent)
                            StatusPill(
                                if (probe.optBoolean("selinux_enforcing")) "SELinux Enforcing" else "Permissive",
                                if (probe.optBoolean("selinux_enforcing")) Emerald else Crimson
                            )
                            StatusPill("Page ${probe.optLong("page_size", 4096) / 1024}KB", CyanAccent)
                            StatusPill("DNS 127.0.53.1 -> :${state.dnsPort}", Emerald)
                            val vpnLabel = when {
                                state.vpnProxyMode == "off" -> "VPN Proxy: OFF"
                                state.vpnProxyMode == "on" -> "VPN Proxy: ON :${state.vpnProxyPort}"
                                state.vpnActive -> "VPN Proxy: AUTO (VPN :${state.vpnProxyPort})"
                                else -> "VPN Proxy: AUTO (Direct)"
                            }
                            StatusPill(
                                vpnLabel,
                                if (state.vpnProxyMode == "on" || (state.vpnProxyMode == "auto" && state.vpnActive)) Emerald else TextSecondary
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = if (state.daemonConnected) onRefresh else onConnect,
                            colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                        ) {
                            Text(if (state.daemonConnected) "Refresh" else "Connect Daemon", fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = onOpenDeployDistro,
                            enabled = state.daemonConnected && !state.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark)
                        ) {
                            Text("Deploy Distro", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(onClick = onQuickAlpine, enabled = state.daemonConnected && !state.busy) {
                            Text("Quick Alpine")
                        }
                        OutlinedButton(onClick = onImportAbox, enabled = state.daemonConnected && !state.busy) {
                            Text("Import .abox")
                        }
                        OutlinedButton(onClick = onSafImport, enabled = state.daemonConnected && !state.busy) {
                            Text("SAF Tarball")
                        }
                        OutlinedButton(onClick = onCycleVpnProxy, enabled = state.daemonConnected && !state.busy) {
                            Text("VPN: ${state.vpnProxyMode.uppercase()}")
                        }
                    }
                }
            }
        }

        if (state.configs.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Column(Modifier.padding(18.dp)) {
                        Text("No Linux instances yet", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Tap 'Connect Daemon' to launch aegisd via KernelSU App Profile, then deploy an Alpine host or import any ARM64/x86_64 rootfs tarball via Android SAF.",
                            color = TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }

        items(state.configs, key = { it.id }) { cfg ->
            InstanceCard(
                cfg = cfg,
                live = state.liveStatuses[cfg.id],
                daemonConnected = state.daemonConnected,
                busy = state.busy,
                onStart = { onStart(cfg) },
                onStop = { onStop(cfg.id) },
                onToggleFreeze = { frozen -> onToggleFreeze(cfg.id, frozen) },
                onTrim = { onTrim(cfg.id) },
                onDelete = { onDelete(cfg.id) },
                onTerminal = { onTerminal(cfg.id) },
                onDesktop = { onDesktop(cfg.id) },
                onCreateCheckpoint = { onCreateCheckpoint(cfg) },
                onRollbackCheckpoint = { onRollbackCheckpoint(cfg) },
                onCommitCheckpoint = { onCommitCheckpoint(cfg) },
                onCycleGpuMode = { onCycleGpuMode(cfg) },
                onCycleDriverProfile = { onCycleDriverProfile(cfg) },
                onCycleSudoPolicy = { onCycleSudoPolicy(cfg) },
                onCyclePowerProfile = { onCyclePowerProfile(cfg) },
                onToggleAutoStart = { onToggleAutoStart(cfg) },
                onToggleOciCtl = { onToggleOciCtl(cfg) },
                onExportAbox = { onExportAbox(cfg) },
                onCopySudoToken = { onCopySudoToken(cfg.id) },
                onSendSafFile = { onSendSafFile(cfg.id) },
            )
        }
    }
}

@Composable
private fun InstanceCard(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    busy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleFreeze: (Boolean) -> Unit,
    onTrim: () -> Unit,
    onDelete: () -> Unit,
    onTerminal: () -> Unit,
    onDesktop: () -> Unit,
    onCreateCheckpoint: () -> Unit,
    onRollbackCheckpoint: () -> Unit,
    onCommitCheckpoint: () -> Unit,
    onCycleGpuMode: () -> Unit,
    onCycleDriverProfile: () -> Unit,
    onCycleSudoPolicy: () -> Unit,
    onCyclePowerProfile: () -> Unit,
    onToggleAutoStart: () -> Unit,
    onToggleOciCtl: () -> Unit,
    onExportAbox: () -> Unit,
    onCopySudoToken: () -> Unit,
    onSendSafFile: () -> Unit,
) {
    val running = live != null
    val frozen = live?.state == "Frozen"

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(cfg.name, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TextPrimary)
                    Text(
                        "${cfg.distro} · Sparse ext4 ${cfg.sizeGb}GB · UID ${60000 + cfg.id}",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (live?.pidNsActive == true) {
                        StatusPill("PID_NS", CyanAccent)
                    }
                    if (live?.ociCtlEnabled == true) {
                        StatusPill("OCI-CLI", Emerald)
                    }
                    if (cfg.hasCheckpoint) {
                        StatusPill("OVERLAY SNAPSHOT", Amber)
                    }
                    StatusPill(
                        text = live?.state?.uppercase() ?: "STOPPED",
                        color = when {
                            frozen -> Amber
                            running -> Emerald
                            else -> TextSecondary
                        }
                    )
                }
            }

            if (live != null) {
                val memMb = live.memoryBytes / (1024 * 1024)
                val gpuLabel = when (live.gpuModeActive) {
                    "track1_adreno_turnip" -> "GPU:Turnip"
                    "track2_virgl_venus" -> "GPU:VirGL"
                    else -> "GPU:CPU"
                }
                Text(
                    "Tasks: ${live.taskCount} · RAM: ${memMb} MiB · ${live.securityTier} · $gpuLabel" +
                        if (live.overlayActive) " · OverlayFS" else "",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = CyanAccent
                )
            }

            // Primary runtime actions
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!running) {
                    Button(
                        onClick = onStart,
                        enabled = daemonConnected && !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                    ) {
                        Text("Start", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = onExportAbox,
                        enabled = daemonConnected && !busy && !cfg.hasCheckpoint
                    ) {
                        Text(
                            if (cfg.hasCheckpoint) "Commit to Export" else "Export .abox",
                            color = if (cfg.hasCheckpoint) TextSecondary else CyanAccent
                        )
                    }
                    OutlinedButton(onClick = onDelete, enabled = !busy) {
                        Text("Delete", color = Crimson)
                    }
                } else {
                    Button(
                        onClick = onDesktop,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                    ) {
                        Text("Desktop", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onTerminal,
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark)
                    ) {
                        Text("Terminal", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = onStop) {
                        Text("Stop", color = Crimson)
                    }
                    OutlinedButton(onClick = onSendSafFile, enabled = !busy) {
                        Text("Send File")
                    }
                    OutlinedButton(onClick = { onToggleFreeze(frozen) }) {
                        Text(if (frozen) "Thaw" else "Freeze")
                    }
                    OutlinedButton(onClick = onTrim) {
                        Text("fstrim")
                    }
                }
            }

            // Single-layer OverlayFS Checkpoint + M2b GPU Track / Driver Slot row
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val gpuChip = when (cfg.gpuMode) {
                    "track1_adreno_turnip" -> "GPU: Adreno Turnip"
                    "track2_virgl_venus" -> "GPU: VirGL/Venus"
                    "track3_software" -> "GPU: CPU Software"
                    else -> "GPU: Auto"
                }
                OutlinedButton(
                    onClick = onCycleGpuMode,
                    enabled = !running && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(gpuChip, fontSize = 11.sp, color = CyanAccent)
                }
                OutlinedButton(
                    onClick = onCycleDriverProfile,
                    enabled = !running && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (cfg.driverProfile.isBlank()) "Driver: System Mesa" else "Driver: ${cfg.driverProfile}",
                        fontSize = 11.sp,
                        color = TextSecondary
                    )
                }
                val sudoChip = when (cfg.sudoPolicy) {
                    "require_token" -> "Sudo: Token Gate"
                    "disabled" -> "Sudo: Disabled"
                    else -> "Sudo: Passwordless"
                }
                OutlinedButton(
                    onClick = onCycleSudoPolicy,
                    enabled = !running && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        sudoChip,
                        fontSize = 11.sp,
                        color = if (cfg.sudoPolicy == "disabled") Crimson else Amber
                    )
                }
                if (cfg.sudoPolicy == "require_token") {
                    OutlinedButton(
                        onClick = onCopySudoToken,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Copy Sudo Token", fontSize = 11.sp, color = Emerald)
                    }
                }
                val powerChip = when (cfg.powerProfile) {
                    "performance" -> "Power: Performance"
                    "server" -> "Power: Server"
                    else -> "Power: Balanced"
                }
                OutlinedButton(
                    onClick = onCyclePowerProfile,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        powerChip,
                        fontSize = 11.sp,
                        color = when (cfg.powerProfile) {
                            "performance" -> Amber
                            "server" -> CyanAccent
                            else -> Emerald
                        }
                    )
                }
                OutlinedButton(
                    onClick = onToggleAutoStart,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (cfg.autoStart) "AutoStart: ON" else "AutoStart: OFF",
                        fontSize = 11.sp,
                        color = if (cfg.autoStart) Emerald else TextSecondary
                    )
                }
                OutlinedButton(
                    onClick = onToggleOciCtl,
                    enabled = !running && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (cfg.enableOciCtl) "OCI CLI: ON" else "OCI CLI: OFF",
                        fontSize = 11.sp,
                        color = if (cfg.enableOciCtl) Amber else TextSecondary
                    )
                }
                if (!cfg.hasCheckpoint) {
                    OutlinedButton(
                        onClick = onCreateCheckpoint,
                        enabled = daemonConnected && !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Create OverlayFS Checkpoint", fontSize = 11.sp, color = Amber)
                    }
                } else {
                    OutlinedButton(
                        onClick = onRollbackCheckpoint,
                        enabled = daemonConnected && !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Rollback (1s)", fontSize = 11.sp, color = Crimson)
                    }
                    OutlinedButton(
                        onClick = onCommitCheckpoint,
                        enabled = daemonConnected && !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Commit Snapshot", fontSize = 11.sp, color = Emerald)
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopTab(vm: AegisViewModel, state: AegisUiState) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val instId = state.desktopInstanceId ?: state.liveStatuses.keys.firstOrNull()
    var imeInput by remember { mutableStateOf("") }
    // Auto-collapse HUD in landscape & while soft keyboard is open so SurfaceView stays spacious!
    var hudExpanded by remember(isLandscape) { mutableStateOf(!isLandscape) }
    var shortcutBarVisible by remember(isLandscape) { mutableStateOf(!isLandscape) }
    val showHudBody = hudExpanded && !isImeVisible

    DisposableEffect(Unit) {
        onDispose {
            if (state.activeExternalDisplayId == null) {
                vm.detachDesktopSurface()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(if (isLandscape) 4.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 4.dp else 8.dp)
    ) {
        // Collapsible HUD header card (compact 1-row bar in landscape, full controls on expand)
        Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(10.dp)) {
            Column(Modifier.padding(if (isLandscape) 6.dp else 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusPill(state.gpuTrackLabel, if (state.desktopConnected) Emerald else Amber)
                        StatusPill("${state.desktopFps}/${state.displayRefreshHz}Hz · ${state.desktopTotalFrames}f", CyanAccent)
                        StatusPill(if (state.touchpadMode) "TRACKPAD" else "TOUCH", CyanAccent)
                        if (state.audioBytesPlayed > 0) {
                            StatusPill("AAudio ${state.audioBytesPlayed / 1024}KB", Emerald)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!state.desktopConnected && instId != null) {
                            OutlinedButton(
                                onClick = { vm.reconnectDesktopPresenter() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Reconnect", fontSize = 10.sp, color = Amber)
                            }
                        }
                        OutlinedButton(
                            onClick = { hudExpanded = !hudExpanded },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(if (hudExpanded) "HUD ▴" else "HUD ▾", fontSize = 10.sp, color = CyanAccent)
                        }
                        OutlinedButton(
                            onClick = { shortcutBarVisible = !shortcutBarVisible },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(if (shortcutBarVisible) "Keys ▴" else "Keys ▾", fontSize = 10.sp, color = TextSecondary)
                        }
                    }
                }
                if (showHudBody) {
                    Text(
                        text = state.desktopStatus,
                        color = TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = { instId?.let { vm.launchRealX11Desktop(it) } },
                            enabled = instId != null && !state.x11Booting,
                            colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Start X11 Desktop", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        Button(
                            onClick = { instId?.let { vm.launch3dGpuDemo(it) } },
                            enabled = instId != null && !state.x11Booting,
                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("3D GPU Gears", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { vm.toggleTouchpadMode() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(if (state.touchpadMode) "Touch Mode" else "Trackpad", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { instId?.let { vm.testContainerAudio(it) } },
                            enabled = instId != null,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Test AAudio", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                if (!clip.isNullOrEmpty()) vm.sendDesktopText(clip)
                            },
                            enabled = state.desktopConnected,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Paste Clipboard", fontSize = 12.sp)
                        }
                        state.externalMonitors.forEach { mon ->
                            val active = state.activeExternalDisplayId == mon.displayId
                            Button(
                                onClick = { vm.toggleExternalMonitor(context, mon.displayId) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (active) Amber else CyanAccent,
                                    contentColor = BgDark
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (active) "Disconnect DP" else "DP ${mon.width}x${mon.height}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }

        // Main Zero-Copy ASurfaceControl SurfaceView (minimum height guaranteed so IME/landscape never collapses it!)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .heightIn(min = 160.dp)
                .background(TerminalBg, RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (instId == null) {
                Text(
                    "Start a Linux instance on the Instances tab first.",
                    color = TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            } else if (state.activeExternalDisplayId != null) {
                // Phone screen becomes a full-screen multi-touch precision trackpad while external DP shows desktop!
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { vm.sendPointerClick(1) },
                                onLongPress = { vm.sendPointerClick(3) }
                            )
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                vm.sendPointerRelative(dragAmount.x, dragAmount.y)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "USB-C DP External Monitor Active\nSlide anywhere to move cursor · Tap = Left Click · Long Press = Right Click\nCursor: (${state.pointerX}, ${state.pointerY})",
                        color = CyanAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            } else {
                BoxWithConstraints(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    // Fit the largest 16:9 SurfaceView strictly inside available box (never overlaps IME/buttons!)
                    val aspect = 16f / 9f
                    val fitW = if (maxWidth / aspect <= maxHeight) maxWidth else maxHeight * aspect
                    val fitH = fitW / aspect
                    AndroidView(
                        modifier = Modifier.size(fitW, fitH),
                        factory = { ctx ->
                        SurfaceView(ctx).apply {
                            isFocusable = true
                            isFocusableInTouchMode = true
                            var surfaceAttached = false
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) {
                                    // Wait for authoritative surfaceChanged(w, h) so initial ASurfaceTransaction_setGeometry has real dims!
                                    surfaceAttached = false
                                }

                                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                                    if (w <= 0 || h <= 0) return
                                    if (!surfaceAttached) {
                                        surfaceAttached = true
                                        vm.attachDesktopSurface(instId, holder.surface, 1280, 720, w, h, testPattern = false)
                                    } else {
                                        vm.updateDesktopSurfaceSize(w, h)
                                    }
                                }

                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                    surfaceAttached = false
                                    vm.detachDesktopSurface()
                                }
                            })
                            var lastX = 0f
                            var lastY = 0f
                            setOnTouchListener { v, ev ->
                                v.requestFocus()
                                val tpMode = vm.state.value.touchpadMode
                                val vw = v.width.coerceAtLeast(1)
                                val vh = v.height.coerceAtLeast(1)
                                when (ev.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        lastX = ev.x
                                        lastY = ev.y
                                        if (!tpMode) {
                                            val dx = (ev.x * vm.state.value.desktopWidth / vw).toInt()
                                            val dy = (ev.y * vm.state.value.desktopHeight / vh).toInt()
                                            vm.sendPointerAbsolute(dx, dy)
                                            vm.sendPointerButton(1, true)
                                        }
                                    }
                                    MotionEvent.ACTION_MOVE -> {
                                        if (tpMode) {
                                            vm.sendPointerRelative(ev.x - lastX, ev.y - lastY)
                                            lastX = ev.x
                                            lastY = ev.y
                                        } else {
                                            val dx = (ev.x * vm.state.value.desktopWidth / vw).toInt()
                                            val dy = (ev.y * vm.state.value.desktopHeight / vh).toInt()
                                            vm.sendPointerAbsolute(dx, dy)
                                        }
                                    }
                                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                        if (!tpMode) {
                                            vm.sendPointerButton(1, false)
                                        } else if (ev.eventTime - ev.downTime < 180) {
                                            vm.sendPointerClick(1)
                                        }
                                    }
                                }
                                true
                            }
                            setOnCapturedPointerListener { _, ev ->
                                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                                    vm.sendPointerRelative(ev.x, ev.y)
                                } else if (ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
                                    vm.sendPointerButton(1, true)
                                } else if (ev.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) {
                                    vm.sendPointerButton(1, false)
                                }
                                true
                            }
                            setOnKeyListener { _, _, keyEvent ->
                                val sym = NativeDisplayBridge.androidKeyToX11KeySym(keyEvent)
                                if (sym != null) {
                                    when (keyEvent.action) {
                                        KeyEvent.ACTION_DOWN -> vm.sendX11KeySym(sym, true)
                                        KeyEvent.ACTION_UP -> vm.sendX11KeySym(sym, false)
                                    }
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    }
                )
                }
            }
        }

        if (shortcutBarVisible) {
            // Virtual workstation shortcut bar + mouse buttons (collapsible in landscape)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    "L-Click" to { vm.sendPointerClick(1) },
                    "R-Click" to { vm.sendPointerClick(3) },
                    "Wheel+" to { vm.sendPointerClick(4) },
                    "Wheel-" to { vm.sendPointerClick(5) },
                    "ESC" to { vm.tapX11KeySym(0xFF1B) },
                    "TAB" to { vm.tapX11KeySym(0xFF09) },
                    "ENTER" to { vm.tapX11KeySym(0xFF0D) },
                    "CTRL+C" to { vm.tapX11Chord(0xFFE3, 'c'.code) },
                    "SUPER" to { vm.tapX11KeySym(0xFFEB) },
                ).forEach { (label, act) ->
                    OutlinedButton(
                        onClick = act,
                        enabled = state.desktopConnected,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    }
                }
            }

            // Android IME text bridge -> X11 XTEST (ASCII + Unicode / CJK)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = imeInput,
                    onValueChange = { imeInput = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("Type text / Unicode to X11 (IME bridge)...", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                )
                Button(
                    onClick = {
                        vm.sendDesktopText(imeInput + "\n")
                        imeInput = ""
                    },
                    enabled = state.desktopConnected,
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                ) {
                    Text("Send", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun TerminalTab(
    state: AegisUiState,
    onSend: (String) -> Unit,
    onClear: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val scroll = rememberScrollState()

    LaunchedEffect(state.terminalLog.length) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val ptyUid = state.activePtyInstanceId?.let { id ->
                state.liveStatuses[id]?.laneAUid ?: (60000 + id)
            }
            Text(
                text = if (state.activePtyInstanceId != null)
                    "PTY Attached: Instance #${state.activePtyInstanceId} (Lane A UID $ptyUid)"
                else "No active PTY session",
                color = CyanAccent,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
            OutlinedButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                Text("Clear", fontSize = 11.sp)
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(TerminalBg, RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                .padding(10.dp)
                .verticalScroll(scroll)
        ) {
            Text(
                text = state.terminalLog,
                color = Color(0xFFD1FAE5),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "ESC" to "\u001B",
                "TAB" to "\t",
                "CTRL+C" to "\u0003",
                "id" to "id\n",
                "sudo id" to "sudo id\n",
                "uname -a" to "uname -a\n",
            ).forEach { (label, payload) ->
                OutlinedButton(
                    onClick = { onSend(payload) },
                    enabled = state.activePtyInstanceId != null,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Enter Linux command...", fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
            )
            Button(
                onClick = {
                    onSend(input + "\n")
                    input = ""
                },
                enabled = state.activePtyInstanceId != null,
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
            ) {
                Text("Run", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DiagnosticsTab(
    state: AegisUiState,
    onRunSelfTest: (Int) -> Unit,
    onImportDriver: () -> Unit,
    onDeleteDriver: (String) -> Unit,
    onCycleScreenOffFreeze: () -> Unit,
    onToggleBootAutoStart: () -> Unit,
    onResetBootBreaker: () -> Unit,
    onTracelessUninstall: () -> Unit,
) {
    val runningId = state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }?.id
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Power, Screen-Off Auto-Freeze & Safe Boot (v1.0 GA)", fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    "Balanced containers automatically freeze via cgroup.freeze after screen-off and thaw instantaneously on screen-on. Performance & Server profiles stay awake. Boot auto-start runs strictly in App space (zero /data/adb scripts) with a 2-strike crash-loop circuit breaker.",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onCycleScreenOffFreeze) {
                        val label = if (state.screenOffFreezeDelaySec == 0) "Screen-Off Freeze: OFF"
                        else "Screen-Off Freeze: ${state.screenOffFreezeDelaySec}s"
                        Text(label, fontSize = 12.sp, color = CyanAccent)
                    }
                    OutlinedButton(onClick = onToggleBootAutoStart) {
                        Text(
                            if (state.bootAutoStartEnabled) "Boot Auto-Start: ON" else "Boot Auto-Start: OFF",
                            fontSize = 12.sp,
                            color = if (state.bootAutoStartEnabled) Emerald else TextSecondary
                        )
                    }
                    if (state.bootCircuitTripped) {
                        OutlinedButton(onClick = onResetBootBreaker) {
                            Text("Reset Tripped Breaker", fontSize = 12.sp, color = Crimson)
                        }
                    }
                }
                Text(
                    "16KB Page Size & OpenCL Note: Ubuntu 24.04, Debian 13 & Arch are 16KB-ready. For OpenCL inside Linux guests, install distro mesa-opencl-icd and run with RUSTICL_ENABLE=zink (stock KGSL does not support Gallium freedreno).",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("External GPU Driver Overlay Slot (Track 1 Turnip / Vulkan)", fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    "Import Linux glibc/musl Turnip KGSL Vulkan .so + Khronos ICD .json (or .zip) via SAF into read-only /run/aegis/drivers — never pollutes Linux distro apt/apk packages. Note: Android Bionic AdrenoTools .so binaries are incompatible with glibc/musl Linux containers.",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Button(
                    onClick = onImportDriver,
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                ) {
                    Text("Import Driver Overlay (SAF)", fontWeight = FontWeight.Bold)
                }
                if (state.driverProfiles.isEmpty()) {
                    Text("No custom driver overlays installed (using Track 2 VirGL/Venus or distro Mesa).", color = TextSecondary, fontSize = 12.sp)
                } else {
                    state.driverProfiles.forEach { prof ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("· $prof", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = CyanAccent)
                            OutlinedButton(
                                onClick = { onDeleteDriver(prof) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Text("Remove", fontSize = 11.sp, color = Crimson)
                            }
                        }
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Red-Line Security & v1.0 GA Self-Check", fontWeight = FontWeight.Bold, color = TextPrimary)
                Button(
                    onClick = { runningId?.let(onRunSelfTest) },
                    enabled = runningId != null,
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark)
                ) {
                    Text(if (runningId != null) "Run Self-Check on #$runningId" else "Start an instance first")
                }
                if (state.selfTestLog.isNotBlank()) {
                    Text(
                        text = state.selfTestLog,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFD1FAE5)
                    )
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Live Kernel & Cgroup Probe", fontWeight = FontWeight.Bold, color = TextPrimary)
                val probe = state.probeJson
                if (probe == null) {
                    Text("Connect to aegisd to inspect kernel capabilities.", color = TextSecondary, fontSize = 13.sp)
                } else {
                    Text(
                        text = probe.toString(2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFBAE6FD)
                    )
                }
            }
        }

        HorizontalDivider(color = Color(0xFF1E293B))

        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF201216))) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("One-Click Traceless Uninstall (Red Line #3)", fontWeight = FontWeight.Bold, color = Crimson)
                Text(
                    "Stops all containers & presenter via cgroup.kill, removes v2/v1 cgroup slices, exits aegisd (releasing AUTOCLEAR loops), erases private vault/, and opens Android Uninstall. Zero system/module traces left.",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Button(
                    onClick = onTracelessUninstall,
                    colors = ButtonDefaults.buttonColors(containerColor = Crimson, contentColor = Color.White)
                ) {
                    Text("Wipe & Uninstall Tracelessly", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun OciTab(
    state: AegisUiState,
    onOpenPullDialog: () -> Unit,
    onOpenComposeDialog: () -> Unit,
    onOpenRegistrySettings: () -> Unit,
    onImportDockerSave: () -> Unit,
    onOpenCreateVolume: () -> Unit,
    onCancelComposeDeploy: () -> Unit,
    onStartPod: (String) -> Unit,
    onStopPod: (String) -> Unit,
    onDeletePod: (String) -> Unit,
    onRunImage: (OciImageRecord) -> Unit,
    onDeleteImage: (String) -> Unit,
    onDeleteVolume: (String) -> Unit,
    onStartContainer: (OciContainerConfig) -> Unit,
    onStopContainer: (Int) -> Unit,
    onEditContainer: (OciContainerConfig) -> Unit,
    onTrimContainer: (Int) -> Unit,
    onViewLogs: (Int) -> Unit,
    onShell: (Int) -> Unit,
    onDeleteContainer: (Int) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Hardened Native OCI Runner & Pods (v1.2.0)", fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        state.statusBanner,
                        color = CyanAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    Text(
                        "Transparent smoltcp tun0 TCP/UDP via App AF_UNIX relay (VPN-safe, zero iptables), Opt-In Compose Pods with sibling DNS, unified HEALTHCHECK, Keystore secrets & HTTPS Mirrors.",
                        color = TextSecondary,
                        fontSize = 11.sp,
                    )
                    val tunCapable = state.probeJson?.optBoolean("has_netns_tun", false) == true
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusPill(
                            if (tunCapable && state.netRelayActive) "TUN0 RELAY: READY" else "TUN0: PROXY FALLBACK",
                            if (tunCapable && state.netRelayActive) Emerald else Amber,
                        )
                        if (state.livePods.isNotEmpty()) {
                            StatusPill("Pods: ${state.livePods.size}", CyanAccent)
                        }
                        if (state.ociMirrors.isNotEmpty()) {
                            StatusPill("Mirrors: ${state.ociMirrors.size}", CyanAccent)
                        }
                        if (state.ociRegistryCreds.isNotEmpty()) {
                            StatusPill("Keystore Logins: ${state.ociRegistryCreds.size}", Emerald)
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onOpenPullDialog,
                            enabled = !state.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                        ) {
                            Text("Pull OCI Image", fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = onOpenComposeDialog,
                            enabled = state.daemonConnected && !state.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                        ) {
                            Text("Deploy Compose", fontWeight = FontWeight.Bold)
                        }
                        if (state.composeDeployInProgress) {
                            OutlinedButton(onClick = onCancelComposeDeploy) {
                                Text("Cancel Deploy", color = Crimson, fontWeight = FontWeight.Bold)
                            }
                        }
                        OutlinedButton(onClick = onOpenRegistrySettings, enabled = !state.busy) {
                            Text("Mirrors & Logins", color = CyanAccent)
                        }
                        OutlinedButton(onClick = onImportDockerSave, enabled = !state.busy) {
                            Text("Import docker save")
                        }
                        OutlinedButton(
                            onClick = onOpenCreateVolume,
                            enabled = state.daemonConnected && !state.busy,
                        ) {
                            Text("New Volume")
                        }
                    }
                }
            }
        }

        // 0. Opt-In Compose Pods
        val allPodIds = (state.ociPods.map { it.podId } + state.livePods.keys).distinct()
        if (allPodIds.isNotEmpty()) {
            item {
                Text(
                    "Compose Pods (${allPodIds.size})",
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                    fontSize = 14.sp,
                )
            }
            items(allPodIds, key = { "pod_$it" }) { pid ->
                val rec = state.ociPods.firstOrNull { it.podId == pid }
                val livePod = state.livePods[pid]
                val members = state.ociContainers.filter { it.podId == pid }
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(rec?.name ?: livePod?.name ?: pid, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                                Text(
                                    "$pid · ${members.size} service(s)" +
                                        if (livePod != null && livePod.serviceHosts.isNotEmpty())
                                            " · DNS: ${livePod.serviceHosts.joinToString(", ")} -> 127.0.0.1"
                                        else "",
                                    color = TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (livePod?.tunActive == true) {
                                    StatusPill("TUN0", Emerald)
                                }
                                StatusPill(
                                    if (livePod != null) "POD ONLINE" else "STOPPED",
                                    if (livePod != null) Emerald else TextSecondary,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (livePod != null) {
                                OutlinedButton(
                                    onClick = { onStopPod(pid) },
                                    enabled = !state.busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                ) {
                                    Text("Stop Pod", color = Amber, fontSize = 11.sp)
                                }
                            } else if (members.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { onStartPod(pid) },
                                    enabled = state.daemonConnected && !state.busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                ) {
                                    Text("Start Pod", color = Emerald, fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = { onDeletePod(pid) },
                                enabled = !state.busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text("Delete Pod", color = Crimson, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // 1. OCI Containers
        item {
            Text(
                "OCI Containers (${state.ociContainers.size})",
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                fontSize = 14.sp,
            )
        }
        if (state.ociContainers.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Text(
                        "No OCI containers yet. Pull nginx:alpine, redis:7-alpine, postgres:16-alpine, or busybox below and tap Run.",
                        modifier = Modifier.padding(14.dp),
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            items(state.ociContainers, key = { "oci_ct_${it.id}" }) { ct ->
                val live = state.liveStatuses[ct.id]
                val running = live != null && live.state == "Running"
                val crashLoop = live?.ociCrashLoop == true
                val hasLanPort = ct.ports.any { it.bindLan }
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val stText = when {
                            crashLoop -> "CRASH-LOOP"
                            running -> "RUNNING"
                            live?.ociExitCode != null -> "EXIT(${live.ociExitCode})"
                            else -> "STOPPED"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                ct.name,
                                modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            StatusPill(
                                text = stText,
                                color = when {
                                    crashLoop -> Crimson
                                    running -> Emerald
                                    else -> TextSecondary
                                },
                            )
                        }
                        Text(
                            "${ct.imageRef} · UID ${ct.ociUidBase}+99 · ${ct.sizeGb}GB",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            StatusPill(
                                text = if (ct.networkMode == "isolated_net_ns") "NETNS" else "HOST ⚠",
                                color = if (ct.networkMode == "isolated_net_ns") Emerald else Amber,
                            )
                            if (live?.ociTunActive == true) {
                                StatusPill(text = "TUN0", color = Emerald)
                            }
                            if (!ct.podId.isNullOrBlank()) {
                                StatusPill(text = "POD:${ct.serviceName ?: ct.podId}", color = CyanAccent)
                            }
                            live?.ociHealthStatus?.let { hst ->
                                val hColor = when (hst) {
                                    "healthy" -> Emerald
                                    "unhealthy" -> Crimson
                                    else -> Amber
                                }
                                StatusPill(text = "HC:${hst.uppercase()}", color = hColor)
                            }
                            if (ct.restartPolicy != "no") {
                                val rc = live?.ociRestartCount ?: 0
                                val lbl = if (ct.restartPolicy == "unless_stopped") "UNLESS-STOP" else "ON-FAIL"
                                StatusPill(
                                    text = if (rc > 0) "$lbl #$rc" else lbl,
                                    color = CyanAccent,
                                )
                            }
                        }
                        if (live != null) {
                            val memMb = live.memoryBytes / (1024 * 1024)
                            val limStr = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else "Auto"
                            Text(
                                "Tasks: ${live.taskCount} · RAM: ${memMb} / $limStr · ${ct.powerProfile} · ${live.securityTier}",
                                color = CyanAccent,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        } else {
                            val limStr = if (ct.memoryLimitMb > 0) "${ct.memoryLimitMb} MiB" else "Auto"
                            Text(
                                "Limits: RAM $limStr · Power: ${ct.powerProfile} · Restart: ${ct.restartPolicy}",
                                color = TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        if (ct.ports.isNotEmpty()) {
                            Text(
                                "Ports: " + ct.ports.joinToString(", ") { p ->
                                    val bind = if (p.bindLan) "0.0.0.0" else "127.0.0.1"
                                    "$bind:${p.hostPort}->:${p.containerPort}/${p.protocol}"
                                } + if (hasLanPort) " ⚠ LAN" else "",
                                color = if (hasLanPort) Amber else CyanAccent,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        if (ct.volumes.isNotEmpty()) {
                            Text(
                                "Volumes: " + ct.volumes.joinToString(", ") { v ->
                                    "${v.volumeName}:${v.targetPath}${if (v.readOnly) ":ro" else ""}"
                                },
                                color = Amber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        if (ct.env.isNotEmpty() || ct.secretEnvKeys.isNotEmpty()) {
                            Text(
                                buildString {
                                    append("Env: ${ct.env.size} var(s)")
                                    if (ct.secretEnvKeys.isNotEmpty()) {
                                        append(" · Keystore Secrets: ${ct.secretEnvKeys.size} (${ct.secretEnvKeys.joinToString(",")})")
                                    }
                                },
                                color = if (ct.secretEnvKeys.isNotEmpty()) Emerald else TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val backingOff = !running && !crashLoop && live != null &&
                                ct.restartPolicy != "no" && live.ociRestartCount > 0
                            if (!running) {
                                Button(
                                    onClick = { onStartContainer(ct) },
                                    enabled = state.daemonConnected && !state.busy,
                                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                                ) {
                                    Text("Start", fontWeight = FontWeight.Bold)
                                }
                                if (backingOff) {
                                    OutlinedButton(onClick = { onStopContainer(ct.id) }) {
                                        Text("Cancel Restart", color = Amber)
                                    }
                                }
                            } else {
                                OutlinedButton(onClick = { onStopContainer(ct.id) }) {
                                    Text("Stop", color = Crimson)
                                }
                                Button(
                                    onClick = { onShell(ct.id) },
                                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                                ) {
                                    Text("Shell", fontWeight = FontWeight.Bold)
                                }
                                OutlinedButton(onClick = { onTrimContainer(ct.id) }, enabled = !state.busy) {
                                    Text("fstrim")
                                }
                            }
                            OutlinedButton(onClick = { onEditContainer(ct) }, enabled = !state.busy) {
                                Text("Edit", color = CyanAccent)
                            }
                            OutlinedButton(onClick = { onViewLogs(ct.id) }) {
                                Text("Logs")
                            }
                            if (!running) {
                                OutlinedButton(onClick = { onDeleteContainer(ct.id) }, enabled = !state.busy) {
                                    Text("Delete", color = Crimson)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Pulled / Imported OCI Images
        item {
            Text(
                "Cached OCI Images (${state.ociImages.size})",
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                fontSize = 14.sp,
            )
        }
        if (state.ociImages.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Text(
                        "No cached OCI images. Tap 'Pull OCI Image' (Docker Hub / GHCR / Quay) or 'Import docker save'.",
                        modifier = Modifier.padding(14.dp),
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            items(state.ociImages, key = { it.id }) { img ->
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(img.reference, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                            val mb = String.format(java.util.Locale.US, "%.1f MB", img.totalBytes / (1024.0 * 1024.0))
                            Text(
                                "linux/${img.arch} · ${img.layerDigests.size} layers · $mb" +
                                    if (img.exposedPorts.isNotEmpty()) " · ports ${img.exposedPorts.joinToString(",")}" else "",
                                color = TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                onClick = { onRunImage(img) },
                                enabled = state.daemonConnected && !state.busy,
                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Text("Run", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { onDeleteImage(img.id) },
                                enabled = !state.busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("Rm", color = Crimson, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // 3. Single-Writer Named Volumes
        item {
            Text(
                "Named Volumes (${state.ociVolumes.size})",
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                fontSize = 14.sp,
            )
        }
        if (state.ociVolumes.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Text(
                        "No Named Volumes. Create a sparse ext4 -b 4096 volume protected by OS flock single-mount locking.",
                        modifier = Modifier.padding(14.dp),
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            items(state.ociVolumes, key = { "vol_${it.name}" }) { vol ->
                val refs = state.ociContainers.filter { ct -> ct.volumes.any { it.volumeName == vol.name } }
                val inUse = refs.isNotEmpty()
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(vol.name, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                                if (inUse) {
                                    StatusPill(text = "IN USE (${refs.size})", color = Amber)
                                }
                            }
                            Text(
                                "Sparse ext4 ${vol.sizeGb}GB · Single-Writer flock Guard" +
                                    if (inUse) " · ${refs.joinToString(", ") { it.name }}" else "",
                                color = TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        OutlinedButton(
                            onClick = { onDeleteVolume(vol.name) },
                            enabled = !state.busy && !inUse,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("Delete", color = if (inUse) TextSecondary else Crimson, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeployComposeDialog(
    initialYaml: String,
    daemonConnected: Boolean,
    onDismiss: () -> Unit,
    onPickYamlFile: () -> Unit,
    onDeploy: (String) -> Unit,
) {
    val sampleWebRedis = """
        name: web-cache
        services:
          redis:
            image: redis:7-alpine
            healthcheck:
              tcp_port: 6379
              interval: 5s
              timeout: 2s
              retries: 3
          web:
            image: nginx:alpine
            ports:
              - "18080:80"
            depends_on:
              redis:
                condition: service_healthy
    """.trimIndent()
    val sampleNginxHealth = """
        name: web-hc
        services:
          web:
            image: nginx:alpine
            ports:
              - "18080:80"
            healthcheck:
              tcp_port: 80
              interval: 10s
              timeout: 3s
              retries: 3
            restart: on-failure
    """.trimIndent()

    var yamlText by remember(initialYaml) { mutableStateOf(initialYaml.ifBlank { sampleNginxHealth }) }
    val previewResult = remember(yamlText) { runCatching { OciComposeParser.parse(yamlText) } }
    val hasLanWarnings = previewResult.getOrNull()?.warnings?.isNotEmpty() == true
    var lanRiskAcknowledged by remember(yamlText) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("Deploy Compose Stack (Opt-In Pod)", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Services share one isolated Pod NetNS with sibling DNS -> 127.0.0.1 and smoltcp tun0 outbound while retaining disjoint 100-ID UID blocks & Mount NS. Host bind mounts, network_mode:host, privileged & build are Fail-Closed blocked.",
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = onPickYamlFile,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("Load .yaml (SAF)", fontSize = 11.sp, color = CyanAccent) }
                    OutlinedButton(
                        onClick = { yamlText = sampleNginxHealth },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("Preset: Nginx+HC", fontSize = 11.sp, color = Emerald) }
                    OutlinedButton(
                        onClick = { yamlText = sampleWebRedis },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("Preset: Web+Redis Pod", fontSize = 11.sp, color = Emerald) }
                }
                OutlinedTextField(
                    value = yamlText,
                    onValueChange = { yamlText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp, max = 240.dp),
                    label = { Text("compose.yaml", fontSize = 11.sp) },
                    textStyle = androidx.compose.ui.text.TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = TextPrimary,
                    ),
                    colors = aegisTextFieldColors(),
                )
                previewResult.onSuccess { stack ->
                    val secretCount = stack.services.sumOf { it.secretEnv.size }
                    Text(
                        "Valid stack '${stack.stackName}' -> Pod '${stack.podId}' · ${stack.services.size} service(s): " +
                            stack.services.joinToString(" -> ") { it.serviceName } +
                            (if (stack.declaredVolumes.isNotEmpty()) " · Vols: ${stack.declaredVolumes.joinToString(",")}" else "") +
                            (if (secretCount > 0) " · Keystore secrets: $secretCount" else ""),
                        color = Emerald,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    for (w in stack.warnings) {
                        Text("⚠ $w", color = Amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (stack.warnings.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Checkbox(
                                checked = lanRiskAcknowledged,
                                onCheckedChange = { lanRiskAcknowledged = it },
                            )
                            Text(
                                "I understand these ports are exposed on 0.0.0.0 LAN",
                                color = Amber,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }.onFailure { err ->
                    Text("Blocked / Invalid YAML: ${err.message}", color = Crimson, fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (previewResult.isSuccess) onDeploy(yamlText) },
                enabled = daemonConnected && previewResult.isSuccess && (!hasLanWarnings || lanRiskAcknowledged),
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
            ) {
                Text("Deploy Pod", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
    )
}

@Composable
private fun PullOciImageDialog(
    onDismiss: () -> Unit,
    onPull: (String) -> Unit,
) {
    var ref by remember { mutableStateOf("nginx:alpine") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("Pull OCI Image (Registry v2)", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Pulls multi-arch linux/arm64 or linux/amd64 manifests over HTTPS into App-private deduplicated SHA-256 cache.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("nginx:alpine", "redis:7-alpine", "busybox:latest").forEach { preset ->
                        OutlinedButton(
                            onClick = { ref = preset },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text(preset, fontSize = 11.sp, color = CyanAccent)
                        }
                    }
                }
                OutlinedTextField(
                    value = ref,
                    onValueChange = { ref = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Image Reference (e.g. nginx:alpine, ghcr.io/org/app:tag)", fontSize = 11.sp) },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (ref.isNotBlank()) onPull(ref.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
            ) {
                Text("Pull", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
    )
}

@Composable
private fun CreateVolumeDialog(
    onDismiss: () -> Unit,
    onCreate: (String, Int) -> Unit,
) {
    var name by remember { mutableStateOf("data_vol") }
    var sizeGb by remember { mutableIntStateOf(1) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("Create Named Volume", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Stored as sparse ext4 -b 4096 under vault/volumes/<name>.img with OS flock single-mount locking (prevents concurrent ext4 corruption).",
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Volume Name", fontSize = 12.sp) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Size:", color = TextSecondary, fontSize = 12.sp)
                    listOf(1, 2, 4, 8).forEach { gb ->
                        OutlinedButton(
                            onClick = { sizeGb = gb },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) {
                            Text("${gb}GB", fontSize = 11.sp, color = if (sizeGb == gb) Emerald else TextSecondary)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (name.isNotBlank()) onCreate(name.trim(), sizeGb) },
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
            ) {
                Text("Create", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
    )
}

@Composable
private fun aegisTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    focusedLabelColor = Emerald,
    unfocusedLabelColor = TextSecondary,
    focusedBorderColor = Emerald,
    unfocusedBorderColor = Color(0xFF334155),
    cursorColor = Emerald,
)

@Composable
private fun OciRegistrySettingsDialog(
    mirrors: List<String>,
    creds: List<RegistryCredSummary>,
    onDismiss: () -> Unit,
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

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("OCI Mirrors & Private Logins", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("1. Docker Hub HTTPS Mirrors (failover order)", fontWeight = FontWeight.Bold, color = CyanAccent, fontSize = 13.sp)
                Text(
                    "Used for public Docker Hub pulls (8s failover, canonical name preserved). Mirrors NEVER receive private credentials.",
                    color = TextSecondary,
                    fontSize = 11.sp,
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
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("+ $preset", fontSize = 11.sp, color = CyanAccent)
                        }
                    }
                }
                if (mirrorList.isEmpty()) {
                    Text("No mirrors configured (direct registry-1.docker.io).", color = TextSecondary, fontSize = 11.sp)
                } else {
                    mirrorList.forEach { m ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("https://$m", color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    val next = mirrorList.filterNot { it == m }
                                    mirrorList = next
                                    onSaveMirrors(next)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text("Rm", color = Crimson, fontSize = 10.sp)
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = mirrorInput,
                        onValueChange = {
                            mirrorInput = it
                            mirrorError = null
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Add mirror host", fontSize = 11.sp) },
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
                                mirrorError = "Enter a mirror hostname (e.g. docker.1ms.run)"
                            } else if (clean.contains('/') || clean.contains('?') || clean.contains('#') ||
                                clean.contains('@') || clean.contains('\\') || clean.any { it <= ' ' }
                            ) {
                                mirrorError = "Invalid mirror host '$clean' (hostname[:port] only, no path/query)"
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
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text("Add", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
                mirrorError?.let { err ->
                    Text(err, color = Crimson, fontSize = 11.sp)
                }

                HorizontalDivider(color = Color(0xFF1E293B))

                Text("2. Private Registry Logins (Keystore AES-256-GCM)", fontWeight = FontWeight.Bold, color = Emerald, fontSize = 13.sp)
                Text(
                    "Encrypted strictly in AndroidKeyStore (0600). Scoped by exact host:port; NEVER leaked across redirects or to mirrors.",
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
                if (creds.isEmpty()) {
                    Text("No saved private registry logins.", color = TextSecondary, fontSize = 11.sp)
                } else {
                    creds.forEach { c ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(c.hostPort, color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                Text("user: ${c.username}", color = Emerald, fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = { onDeleteCred(c.hostPort) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text("Remove", color = Crimson, fontSize = 10.sp)
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = credHost,
                    onValueChange = { credHost = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Registry Host (e.g. ghcr.io, harbor.corp.com:8443)", fontSize = 11.sp) },
                    colors = aegisTextFieldColors(),
                )
                OutlinedTextField(
                    value = credUser,
                    onValueChange = { credUser = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Username", fontSize = 11.sp) },
                    colors = aegisTextFieldColors(),
                )
                OutlinedTextField(
                    value = credPass,
                    onValueChange = { credPass = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text("PAT / Password", fontSize = 11.sp) },
                    colors = aegisTextFieldColors(),
                )
                credError?.let { err ->
                    Text(err, color = Crimson, fontSize = 11.sp)
                }
                Button(
                    onClick = {
                        if (credHost.isBlank() || credUser.isBlank() || credPass.isEmpty()) {
                            credError = "Host, username, and password/PAT are required"
                        } else {
                            credError = null
                            onSaveCred(credHost.trim(), credUser.trim(), credPass)
                            credHost = ""
                            credUser = ""
                            credPass = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                ) {
                    Text("Save Encrypted Login", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done", color = CyanAccent, fontWeight = FontWeight.Bold) }
        },
    )
}

private data class OciContainerFormResult(
    val name: String,
    val networkMode: String,
    val ports: List<OciPortConfig>,
    val volumes: List<OciVolumeMountConfig>,
    val plainEnv: List<String>,
    val secretEnv: Map<String, String>,
    val workingDir: String,
    val user: String,
    val entrypointOverride: List<String>?,
    val cmdOverride: List<String>,
    val memoryLimitMb: Int,
    val powerProfile: String,
    val restartPolicy: String,
    val sizeGb: Int,
)

private data class PortRowDraft(
    val hostPort: String,
    val containerPort: String,
    val protocol: String = "tcp",
    val bindLan: Boolean = false,
)

private data class EnvRowDraft(
    val key: String,
    val value: String,
    val isSecret: Boolean,
)

private fun generateStrongPresetPassword(length: Int = 20): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%^*_-"
    val rng = SecureRandom()
    return buildString(length) {
        repeat(length) { append(alphabet[rng.nextInt(alphabet.length)]) }
    }
}

/** Losslessly format a POSIX argv list using double quotes for arguments containing spaces/quotes. */
private fun formatPosixArgv(args: List<String>): String = args.joinToString(" ") { arg ->
    if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) {
        "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    } else {
        arg
    }
}

/** Losslessly parse a POSIX-quoted argv string (supports `'...'`, `"..."`, and `\` escapes). */
private fun parsePosixArgv(input: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaping = false
    var hasToken = false
    for (ch in input) {
        when {
            escaping -> {
                cur.append(ch)
                escaping = false
                hasToken = true
            }
            inSingle -> {
                if (ch == '\'') inSingle = false else cur.append(ch)
                hasToken = true
            }
            inDouble -> {
                when (ch) {
                    '"' -> inDouble = false
                    '\\' -> escaping = true
                    else -> cur.append(ch)
                }
                hasToken = true
            }
            else -> when {
                ch.isWhitespace() -> {
                    if (hasToken) {
                        out.add(cur.toString())
                        cur.setLength(0)
                        hasToken = false
                    }
                }
                ch == '\'' -> {
                    inSingle = true
                    hasToken = true
                }
                ch == '"' -> {
                    inDouble = true
                    hasToken = true
                }
                ch == '\\' -> {
                    escaping = true
                    hasToken = true
                }
                else -> {
                    cur.append(ch)
                    hasToken = true
                }
            }
        }
    }
    if (escaping || inSingle || inDouble) {
        throw IllegalArgumentException("Unclosed quote or trailing escape in Entrypoint/Cmd")
    }
    if (hasToken) out.add(cur.toString())
    return out
}

@Composable
private fun OciContainerFormDialog(
    image: OciImageRecord?,
    existing: OciContainerConfig?,
    existingSecrets: Map<String, String>,
    secretsLoadError: String?,
    volumes: List<OciVolumeConfig>,
    allImages: List<OciImageRecord>,
    daemonConnected: Boolean,
    onDismiss: () -> Unit,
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
    val initialEnvRows = remember(image?.id, existing?.id) {
        val basePlain = existing?.env ?: image?.env.orEmpty()
        val rows = mutableListOf<EnvRowDraft>()
        for (entry in basePlain) {
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val k = entry.substring(0, eq)
                val v = entry.substring(eq + 1)
                if (k !in existingSecrets) {
                    rows.add(EnvRowDraft(k, v, false))
                }
            }
        }
        for ((sk, sv) in existingSecrets) {
            rows.add(EnvRowDraft(sk, sv, true))
        }
        rows.toList()
    }

    var name by remember { mutableStateOf(initialName) }
    var networkMode by remember { mutableStateOf(existing?.networkMode ?: "isolated_net_ns") }
    var portRows by remember { mutableStateOf(initialPorts) }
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
    var entrypointStr by remember {
        mutableStateOf(if (existing != null) formatPosixArgv(existing.entrypoint) else "")
    }
    var entrypointEdited by remember { mutableStateOf(false) }
    var cmdStr by remember {
        mutableStateOf(if (existing != null) formatPosixArgv(existing.cmd) else "")
    }
    var cmdEdited by remember { mutableStateOf(false) }
    var showRecreatePicker by remember { mutableStateOf(false) }
    var keepCustomCmdOnRecreate by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    fun validateAndBuild(): OciContainerFormResult? {
        if (secretsLoadError != null) {
            validationError = "Refusing to save: Keystore secrets failed to decrypt ($secretsLoadError)"
            return null
        }
        val ports = mutableListOf<OciPortConfig>()
        if (networkMode == "isolated_net_ns") {
            val seen = HashSet<Pair<Int, String>>()
            for (r in portRows) {
                if (r.hostPort.isBlank() && r.containerPort.isBlank()) continue
                val hp = r.hostPort.trim().toIntOrNull()
                val cp = r.containerPort.trim().toIntOrNull()
                if (hp == null || cp == null || hp !in 1024..65535 || cp !in 1..65535) {
                    validationError = "Invalid port '${r.hostPort}:${r.containerPort}' (host 1024..65535, container 1..65535)"
                    return null
                }
                if (!seen.add(hp to r.protocol)) {
                    validationError = "Duplicate host port $hp/${r.protocol}"
                    return null
                }
                ports.add(OciPortConfig(hp, cp, r.protocol, r.bindLan))
            }
        }
        val cleanVols = mutableListOf<OciVolumeMountConfig>()
        val seenVolNames = HashSet<String>()
        val seenTargets = HashSet<String>()
        for (vm in volMounts) {
            val t = vm.targetPath.trim()
            if (vm.volumeName.isBlank()) continue
            if (!t.startsWith("/") || t == "/" || t.split('/').any { it == ".." }) {
                validationError = "Invalid volume mount target '$t' (must be absolute path like /data)"
                return null
            }
            if (!seenVolNames.add(vm.volumeName)) {
                validationError = "Duplicate volume '${vm.volumeName}'"
                return null
            }
            if (!seenTargets.add(t)) {
                validationError = "Duplicate mount target '$t'"
                return null
            }
            cleanVols.add(vm.copy(targetPath = t))
        }
        // Auto-include pending KEY/VALUE draft if the user typed into the inputs without tapping '+ Add -e'
        val effectiveEnvRows = if (newEnvKey.isNotBlank()) {
            val pendingKey = newEnvKey.trim()
            envRows.filterNot { it.key == pendingKey } + EnvRowDraft(pendingKey, newEnvVal, newEnvSecret)
        } else {
            envRows
        }
        val keyRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val plainEnv = mutableListOf<String>()
        val secretEnv = LinkedHashMap<String, String>()
        for (er in effectiveEnvRows) {
            val k = er.key.trim()
            if (k.isEmpty()) continue
            if (!keyRegex.matches(k)) {
                validationError = "Invalid env key '$k' (must match [A-Za-z_][A-Za-z0-9_]*)"
                return null
            }
            if (er.isSecret) {
                secretEnv[k] = er.value
            } else {
                plainEnv.add("$k=${er.value}")
            }
        }
        val parsedEp: List<String>? = try {
            if (existing != null) {
                if (!entrypointEdited) existing.entrypoint else parsePosixArgv(entrypointStr.trim())
            } else {
                if (!entrypointEdited || entrypointStr.isBlank()) null else parsePosixArgv(entrypointStr.trim())
            }
        } catch (e: IllegalArgumentException) {
            validationError = e.message
            return null
        }
        val parsedCmd: List<String> = try {
            if (existing != null) {
                if (!cmdEdited) existing.cmd else parsePosixArgv(cmdStr.trim())
            } else {
                if (!cmdEdited || cmdStr.isBlank()) emptyList() else listOf("/bin/sh", "-c", cmdStr.trim())
            }
        } catch (e: IllegalArgumentException) {
            validationError = e.message
            return null
        }
        validationError = null
        return OciContainerFormResult(
            name = name.trim().ifBlank { initialName },
            networkMode = networkMode,
            ports = ports,
            volumes = cleanVols,
            plainEnv = plainEnv,
            secretEnv = secretEnv,
            workingDir = workingDir.trim(),
            user = userStr.trim(),
            entrypointOverride = parsedEp,
            cmdOverride = parsedCmd,
            memoryLimitMb = memoryLimitMb,
            powerProfile = powerProfile,
            restartPolicy = restartPolicy,
            sizeGb = sizeGb,
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = {
            Text(
                if (existing != null) "Edit ${existing.name}" else "Run ${image!!.reference}",
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (secretsLoadError != null) {
                    Text(
                        "Keystore decrypt error: $secretsLoadError — Saving is disabled to protect existing secrets.",
                        color = Crimson,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (!isEdit) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Presets:", color = TextSecondary, fontSize = 11.sp)
                        OutlinedButton(
                            onClick = {
                                portRows = listOf(PortRowDraft("15432", "5432", "tcp", false))
                                if (envRows.none { it.key == "POSTGRES_PASSWORD" }) {
                                    envRows = envRows + EnvRowDraft("POSTGRES_PASSWORD", generateStrongPresetPassword(), true)
                                }
                                memoryLimitMb = 1024
                                restartPolicy = "unless_stopped"
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("Postgres", fontSize = 10.sp, color = CyanAccent) }
                        OutlinedButton(
                            onClick = {
                                portRows = listOf(PortRowDraft("16379", "6379", "tcp", false))
                                memoryLimitMb = 512
                                restartPolicy = "unless_stopped"
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("Redis", fontSize = 10.sp, color = CyanAccent) }
                        OutlinedButton(
                            onClick = {
                                portRows = listOf(PortRowDraft("18080", "80", "tcp", false))
                                memoryLimitMb = 256
                                restartPolicy = "on_failure"
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("Nginx", fontSize = 10.sp, color = CyanAccent) }
                        OutlinedButton(
                            onClick = {
                                portRows = listOf(
                                    PortRowDraft("19000", "9000", "tcp", false),
                                    PortRowDraft("19001", "9001", "tcp", false),
                                )
                                if (envRows.none { it.key == "MINIO_ROOT_PASSWORD" }) {
                                    envRows = envRows + EnvRowDraft("MINIO_ROOT_USER", "aegisadmin", false) +
                                        EnvRowDraft("MINIO_ROOT_PASSWORD", generateStrongPresetPassword(), true)
                                }
                                memoryLimitMb = 1024
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("MinIO", fontSize = 10.sp, color = CyanAccent) }
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Container Name", fontSize = 11.sp) },
                    colors = aegisTextFieldColors(),
                )

                // Network mode
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { networkMode = "isolated_net_ns" },
                        colors = if (networkMode == "isolated_net_ns")
                            ButtonDefaults.outlinedButtonColors(containerColor = Emerald.copy(alpha = 0.18f))
                        else ButtonDefaults.outlinedButtonColors(),
                    ) {
                        Text("Isolated NetNS", fontSize = 11.sp, color = if (networkMode == "isolated_net_ns") Emerald else TextSecondary)
                    }
                    OutlinedButton(
                        onClick = { networkMode = "host_with_warning" },
                        colors = if (networkMode == "host_with_warning")
                            ButtonDefaults.outlinedButtonColors(containerColor = Amber.copy(alpha = 0.18f))
                        else ButtonDefaults.outlinedButtonColors(),
                    ) {
                        Text("Host Net ⚠", fontSize = 11.sp, color = if (networkMode == "host_with_warning") Amber else TextSecondary)
                    }
                }

                // Ports (TCP + UDP + Opt-in LAN 0.0.0.0)
                if (networkMode == "host_with_warning") {
                    Text(
                        "Warning: Host Network shares Android loopback & abstract Unix sockets on GKI 5.15–6.6.",
                        color = Amber,
                        fontSize = 11.sp,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Publish Ports (-p TCP/UDP)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        OutlinedButton(
                            onClick = { portRows = portRows + PortRowDraft("18080", "80", "tcp", false) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("+ Port", fontSize = 10.sp, color = CyanAccent) }
                    }
                    if (portRows.any { it.bindLan }) {
                        Text(
                            "SECURITY WARNING: LAN 0.0.0.0 exposes this container port to all devices on your Wi-Fi/hotspot!",
                            color = Crimson,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    portRows.forEachIndexed { idx, pr ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(TerminalBg, RoundedCornerShape(8.dp))
                                .padding(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = pr.hostPort,
                                    onValueChange = { v ->
                                        portRows = portRows.toMutableList().also { it[idx] = pr.copy(hostPort = v) }
                                    },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    label = { Text("Host", fontSize = 10.sp) },
                                    colors = aegisTextFieldColors(),
                                )
                                OutlinedTextField(
                                    value = pr.containerPort,
                                    onValueChange = { v ->
                                        portRows = portRows.toMutableList().also { it[idx] = pr.copy(containerPort = v) }
                                    },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    label = { Text("Ctr", fontSize = 10.sp) },
                                    colors = aegisTextFieldColors(),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        val nextProto = if (pr.protocol == "tcp") "udp" else "tcp"
                                        portRows = portRows.toMutableList().also { it[idx] = pr.copy(protocol = nextProto) }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(pr.protocol.uppercase(), fontSize = 10.sp, color = CyanAccent)
                                }
                                OutlinedButton(
                                    onClick = {
                                        portRows = portRows.toMutableList().also { it[idx] = pr.copy(bindLan = !pr.bindLan) }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        if (pr.bindLan) "LAN 0.0.0.0 ⚠" else "127.0.0.1",
                                        fontSize = 10.sp,
                                        color = if (pr.bindLan) Amber else Emerald,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { portRows = portRows.filterIndexed { i, _ -> i != idx } },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text("Rm", fontSize = 10.sp, color = Crimson) }
                            }
                        }
                    }
                }

                // Multi-volume mounts + :ro
                if (volumes.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Named Volumes (-v, :ro)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        OutlinedButton(
                            onClick = {
                                val nextVol = volumes.firstOrNull { v -> volMounts.none { it.volumeName == v.name } }
                                    ?: volumes.first()
                                volMounts = volMounts + OciVolumeMountConfig(nextVol.name, "/data", false)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("+ Volume", fontSize = 10.sp, color = Amber) }
                    }
                    volMounts.forEachIndexed { idx, vmItem ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(TerminalBg, RoundedCornerShape(8.dp))
                                .padding(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                volumes.forEach { v ->
                                    OutlinedButton(
                                        onClick = {
                                            volMounts = volMounts.toMutableList().also { it[idx] = vmItem.copy(volumeName = v.name) }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(v.name, fontSize = 10.sp, color = if (vmItem.volumeName == v.name) Emerald else TextSecondary)
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = vmItem.targetPath,
                                    onValueChange = { t ->
                                        volMounts = volMounts.toMutableList().also { it[idx] = vmItem.copy(targetPath = t) }
                                    },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    label = { Text("Target (e.g. /data)", fontSize = 10.sp) },
                                    colors = aegisTextFieldColors(),
                                )
                                OutlinedButton(
                                    onClick = {
                                        volMounts = volMounts.toMutableList().also { it[idx] = vmItem.copy(readOnly = !vmItem.readOnly) }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(if (vmItem.readOnly) "RO" else "RW", fontSize = 10.sp, color = if (vmItem.readOnly) Amber else Emerald)
                                }
                                OutlinedButton(
                                    onClick = { volMounts = volMounts.filterIndexed { i, _ -> i != idx } },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text("Rm", fontSize = 10.sp, color = Crimson) }
                            }
                        }
                    }
                }

                // Environment Variables (-e) & Keystore Secrets
                Text("Environment (-e) & Keystore Secrets", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                envRows.forEachIndexed { idx, er ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TerminalBg, RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (er.isSecret) "🔒 ${er.key}=••••••••" else "${er.key}=${er.value.take(26)}",
                            color = if (er.isSecret) Emerald else TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                envRows = envRows.toMutableList().also { it[idx] = er.copy(isSecret = !er.isSecret) }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 1.dp),
                        ) { Text(if (er.isSecret) "Sec" else "Clr", fontSize = 9.sp, color = if (er.isSecret) Emerald else TextSecondary) }
                        Spacer(Modifier.width(4.dp))
                        OutlinedButton(
                            onClick = { envRows = envRows.filterIndexed { i, _ -> i != idx } },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 1.dp),
                        ) { Text("x", fontSize = 9.sp, color = Crimson) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newEnvKey,
                        onValueChange = { k ->
                            newEnvKey = k
                            if (OciSecretStore.isLikelySecretEnvKey(k)) newEnvSecret = true
                        },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("KEY", fontSize = 10.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = newEnvVal,
                        onValueChange = { newEnvVal = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        visualTransformation = if (newEnvSecret) PasswordVisualTransformation() else VisualTransformation.None,
                        label = { Text("VALUE", fontSize = 10.sp) },
                        colors = aegisTextFieldColors(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { newEnvSecret = !newEnvSecret },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (newEnvSecret) "🔒 Keystore Secret" else "Plain Env",
                            fontSize = 10.sp,
                            color = if (newEnvSecret) Emerald else TextSecondary,
                        )
                    }
                    Button(
                        onClick = {
                            val k = newEnvKey.trim()
                            if (k.isNotEmpty()) {
                                envRows = envRows.filterNot { it.key == k } + EnvRowDraft(k, newEnvVal, newEnvSecret)
                                newEnvKey = ""
                                newEnvVal = ""
                                newEnvSecret = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text("+ Add -e", fontSize = 10.sp, fontWeight = FontWeight.Bold) }
                }

                // Resources & Restart Policy
                if (!isEdit) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Disk:", color = TextSecondary, fontSize = 11.sp)
                        listOf(1, 2, 4, 8, 16).forEach { gb ->
                            OutlinedButton(
                                onClick = { sizeGb = gb },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text("${gb}G", fontSize = 10.sp, color = if (sizeGb == gb) Emerald else TextSecondary) }
                        }
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("RAM -m:", color = TextSecondary, fontSize = 11.sp)
                    listOf(256 to "256M", 512 to "512M", 1024 to "1G", 2048 to "2G", 4096 to "4G", 0 to "Auto").forEach { (mb, lbl) ->
                        OutlinedButton(
                            onClick = { memoryLimitMb = mb },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text(lbl, fontSize = 10.sp, color = if (memoryLimitMb == mb) CyanAccent else TextSecondary) }
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Power:", color = TextSecondary, fontSize = 11.sp)
                    listOf("server" to "Server", "balanced" to "Balanced", "performance" to "Perf").forEach { (p, lbl) ->
                        OutlinedButton(
                            onClick = { powerProfile = p },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text(lbl, fontSize = 10.sp, color = if (powerProfile == p) Emerald else TextSecondary) }
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("--restart:", color = TextSecondary, fontSize = 11.sp)
                    listOf("no" to "No", "on_failure" to "On-Failure", "unless_stopped" to "Unless-Stopped").forEach { (rp, lbl) ->
                        OutlinedButton(
                            onClick = { restartPolicy = rp },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text(lbl, fontSize = 10.sp, color = if (restartPolicy == rp) Amber else TextSecondary) }
                    }
                }

                // Collapsible Advanced
                OutlinedButton(
                    onClick = { showAdvanced = !showAdvanced },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(if (showAdvanced) "Advanced ▴" else "Advanced (Workdir/User/Cmd) ▾", fontSize = 11.sp, color = TextSecondary)
                }
                if (showAdvanced) {
                    OutlinedTextField(
                        value = workingDir,
                        onValueChange = { workingDir = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("WorkingDir (e.g. /app)", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = userStr,
                        onValueChange = { userStr = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("User (e.g. nginx or 1000:1000)", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = entrypointStr,
                        onValueChange = {
                            entrypointStr = it
                            entrypointEdited = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Entrypoint (POSIX quoted, optional)", fontSize = 11.sp) },
                        placeholder = {
                            val hint = if (image != null && image.entrypoint.isNotEmpty())
                                formatPosixArgv(image.entrypoint) else "default"
                            Text(hint, fontSize = 11.sp, color = TextSecondary)
                        },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = cmdStr,
                        onValueChange = {
                            cmdStr = it
                            cmdEdited = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = {
                            Text(
                                if (isEdit) "Cmd (POSIX quoted, e.g. nginx -g \"daemon off;\")"
                                else "Command Override (optional shell cmd)",
                                fontSize = 11.sp,
                            )
                        },
                        placeholder = {
                            val hint = if (image != null && image.cmd.isNotEmpty())
                                formatPosixArgv(image.cmd) else "image default"
                            Text(hint, fontSize = 11.sp, color = TextSecondary)
                        },
                        colors = aegisTextFieldColors(),
                    )
                }

                // Edit mode: Upgrade / Recreate Rootfs preserving Named Volumes
                if (existing != null && allImages.isNotEmpty()) {
                    HorizontalDivider(color = Color(0xFF1E293B))
                    OutlinedButton(
                        onClick = { showRecreatePicker = !showRecreatePicker },
                        enabled = daemonConnected,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (showRecreatePicker) "Hide Upgrade / Recreate Rootfs ▴" else "Upgrade / Recreate Rootfs (Keep Volumes) ▾",
                            fontSize = 11.sp,
                            color = Amber,
                        )
                    }
                    if (showRecreatePicker) {
                        Text(
                            "Atomically rebuilds rootfs.img & idmap (auto-rolls back on error) while preserving 100% of Named Volumes & secrets.",
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                        Text(
                            "Note: Switching across distros (e.g. Alpine <-> Debian) may map service UIDs differently on existing Named Volumes.",
                            color = Amber,
                            fontSize = 10.sp,
                        )
                        OutlinedButton(
                            onClick = { keepCustomCmdOnRecreate = !keepCustomCmdOnRecreate },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                if (keepCustomCmdOnRecreate) "Keep custom Entrypoint/Cmd: ON" else "Refresh Entrypoint/Cmd from new image",
                                fontSize = 10.sp,
                                color = if (keepCustomCmdOnRecreate) Amber else Emerald,
                            )
                        }
                        allImages.forEach { img ->
                            OutlinedButton(
                                onClick = { onRecreateRootfs(existing, img, keepCustomCmdOnRecreate) },
                                modifier = Modifier.fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("Rebuild from ${img.reference}", fontSize = 11.sp, color = CyanAccent)
                            }
                        }
                    }
                }

                validationError?.let { err ->
                    Text(err, color = Crimson, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        },
        confirmButton = {
            if (existing == null) {
                Button(
                    onClick = { validateAndBuild()?.let(onCreateAndRun) },
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                ) {
                    Text("Create & Run", fontWeight = FontWeight.Bold)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        enabled = secretsLoadError == null,
                        onClick = {
                            validateAndBuild()?.let { f ->
                                onSaveEdit(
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
                                    ),
                                    f.secretEnv,
                                    false,
                                )
                            }
                        },
                    ) { Text("Save", color = if (secretsLoadError == null) CyanAccent else TextSecondary) }
                    Button(
                        onClick = {
                            validateAndBuild()?.let { f ->
                                onSaveEdit(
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
                                    ),
                                    f.secretEnv,
                                    true,
                                )
                            }
                        },
                        enabled = daemonConnected && secretsLoadError == null,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                    ) { Text("Save & Restart", fontWeight = FontWeight.Bold) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
    )
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}
