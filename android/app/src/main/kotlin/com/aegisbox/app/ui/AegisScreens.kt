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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.NativeDisplayBridge
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.core.OciVolumeMountConfig
import com.aegisbox.app.core.VaultManager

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
    var showCreateVolDialog by remember { mutableStateOf(false) }
    var runOciImageTarget by remember { mutableStateOf<OciImageRecord?>(null) }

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

    runOciImageTarget?.let { targetImg ->
        RunOciContainerDialog(
            image = targetImg,
            volumes = state.ociVolumes,
            onDismiss = { runOciImageTarget = null },
            onRun = { name, netMode, ports, vols, customCmd, sizeGb ->
                runOciImageTarget = null
                vm.createAndRunOciContainer(targetImg, name, netMode, ports, vols, customCmd, sizeGb)
            },
        )
    }

    state.ociLogContainerId?.let { logId ->
        AlertDialog(
            onDismissRequest = { vm.closeOciLogs() },
            containerColor = CardDark,
            title = { Text("OCI Container #$logId Logs", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 380.dp)
                        .background(TerminalBg, RoundedCornerShape(8.dp))
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = state.ociLogText,
                        color = Color(0xFFD1FAE5),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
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

    MaterialTheme(colorScheme = AegisColorScheme) {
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
                                "Zero-Kernel-Invasion Hardened Linux & OCI Host · v1.1",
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
                        onImportDockerSave = { safImportOciTarPicker.launch(arrayOf("*/*")) },
                        onOpenCreateVolume = { showCreateVolDialog = true },
                        onRunImage = { img -> runOciImageTarget = img },
                        onDeleteImage = { vm.deleteOciImage(it) },
                        onDeleteVolume = { vm.deleteNamedVolume(it) },
                        onStartContainer = { vm.startOciContainer(it) },
                        onStopContainer = { vm.stopOciContainer(it) },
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
    onImportDockerSave: () -> Unit,
    onOpenCreateVolume: () -> Unit,
    onRunImage: (OciImageRecord) -> Unit,
    onDeleteImage: (String) -> Unit,
    onDeleteVolume: (String) -> Unit,
    onStartContainer: (OciContainerConfig) -> Unit,
    onStopContainer: (Int) -> Unit,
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
                    Text("Hardened Native No-dockerd OCI Runner (v1.1)", fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        state.statusBanner,
                        color = CyanAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    Text(
                        "Default CLONE_NEWNET (abstract Unix sockets isolated even on GKI 5.15), LaneBOciService Seccomp UID/GID fence (1..59999 & 65533 hard-blocked), zero SUID/SGID, single-writer Named Volumes.",
                        color = TextSecondary,
                        fontSize = 11.sp,
                    )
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
                        "No OCI containers yet. Pull nginx:alpine, redis:7-alpine, or busybox below and tap Run.",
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
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(ct.name, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 15.sp)
                                Text(
                                    "${ct.imageRef} · UID ${ct.ociUidBase}..${ct.ociUidBase + 99}",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatusPill(
                                    text = if (ct.networkMode == "isolated_net_ns") "CLONE_NEWNET" else "HOST NET ⚠",
                                    color = if (ct.networkMode == "isolated_net_ns") Emerald else Amber,
                                )
                                val stText = when {
                                    running -> "RUNNING"
                                    live?.ociExitCode != null -> "EXIT(${live.ociExitCode})"
                                    else -> "STOPPED"
                                }
                                StatusPill(
                                    text = stText,
                                    color = if (running) Emerald else TextSecondary,
                                )
                            }
                        }
                        if (ct.ports.isNotEmpty()) {
                            Text(
                                "Ports: " + ct.ports.joinToString(", ") { "127.0.0.1:${it.hostPort} -> :${it.containerPort}" },
                                color = CyanAccent,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        if (ct.volumes.isNotEmpty()) {
                            Text(
                                "Volumes: " + ct.volumes.joinToString(", ") { "${it.volumeName}:${it.targetPath}" },
                                color = Amber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!running) {
                                Button(
                                    onClick = { onStartContainer(ct) },
                                    enabled = state.daemonConnected && !state.busy,
                                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                                ) {
                                    Text("Start", fontWeight = FontWeight.Bold)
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
private fun RunOciContainerDialog(
    image: OciImageRecord,
    volumes: List<OciVolumeConfig>,
    onDismiss: () -> Unit,
    onRun: (String, String, List<OciPortConfig>, List<OciVolumeMountConfig>, String, Int) -> Unit,
) {
    val defaultName = remember(image.id) {
        image.reference.substringBefore(':').substringAfterLast('/').replace(Regex("[^a-zA-Z0-9._-]"), "-")
    }
    val defaultPortStr = remember(image.id) {
        image.exposedPorts.firstOrNull()?.let { p -> "${if (p < 1024) 18000 + p else p}:$p" } ?: ""
    }
    var name by remember { mutableStateOf(defaultName) }
    var networkMode by remember { mutableStateOf("isolated_net_ns") }
    var portSpec by remember { mutableStateOf(defaultPortStr) }
    var selectedVol by remember { mutableStateOf("") }
    var volTarget by remember { mutableStateOf("/data") }
    var customCmd by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardDark,
        title = { Text("Run ${image.reference}", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Container Name", fontSize = 11.sp) },
                )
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
                if (networkMode == "host_with_warning") {
                    Text(
                        "Warning: Host Network shares Android loopback & abstract Unix sockets on GKI 5.15–6.6. Use Isolated NetNS unless required.",
                        color = Amber,
                        fontSize = 11.sp,
                    )
                } else {
                    OutlinedTextField(
                        value = portSpec,
                        onValueChange = { portSpec = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Publish Ports (e.g. 18080:80, 16379:6379)", fontSize = 11.sp) },
                    )
                }
                if (volumes.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Volume:", color = TextSecondary, fontSize = 11.sp)
                        OutlinedButton(
                            onClick = { selectedVol = "" },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("None", fontSize = 11.sp, color = if (selectedVol.isEmpty()) CyanAccent else TextSecondary)
                        }
                        volumes.forEach { v ->
                            OutlinedButton(
                                onClick = { selectedVol = v.name },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(v.name, fontSize = 11.sp, color = if (selectedVol == v.name) Emerald else TextSecondary)
                            }
                        }
                    }
                    if (selectedVol.isNotEmpty()) {
                        OutlinedTextField(
                            value = volTarget,
                            onValueChange = { volTarget = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Volume Mount Target (e.g. /data)", fontSize = 11.sp) },
                        )
                    }
                }
                OutlinedTextField(
                    value = customCmd,
                    onValueChange = { customCmd = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Optional Command Override (leave blank for image default)", fontSize = 11.sp) },
                )
                validationError?.let { err ->
                    Text(err, color = Crimson, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val ports = mutableListOf<OciPortConfig>()
                    if (networkMode == "isolated_net_ns" && portSpec.isNotBlank()) {
                        val seenHostPorts = HashSet<Int>()
                        for (rawSeg in portSpec.split(',')) {
                            val seg = rawSeg.trim()
                            if (seg.isEmpty()) continue
                            val parts = seg.split(':')
                            val hp = parts.getOrNull(0)?.trim()?.toIntOrNull()
                            val cp = parts.getOrNull(1)?.trim()?.toIntOrNull()
                            if (parts.size != 2 || hp == null || cp == null || hp !in 1024..65535 || cp !in 1..65535) {
                                validationError = "Invalid port mapping '$seg' (use hostPort:containerPort with host 1024..65535, container 1..65535)"
                                return@Button
                            }
                            if (!seenHostPorts.add(hp)) {
                                validationError = "Duplicate host port $hp"
                                return@Button
                            }
                            ports.add(OciPortConfig(hp, cp))
                        }
                    }
                    val vols = if (selectedVol.isNotEmpty()) {
                        val t = volTarget.trim()
                        if (!t.startsWith("/") || t == "/" || t.split('/').any { it == ".." }) {
                            validationError = "Invalid volume mount target '$t' (must be absolute path like /data)"
                            return@Button
                        }
                        listOf(OciVolumeMountConfig(selectedVol, t, false))
                    } else emptyList()
                    validationError = null
                    onRun(name, networkMode, ports, vols, customCmd, 2)
                },
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
            ) {
                Text("Create & Run", fontWeight = FontWeight.Bold)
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
