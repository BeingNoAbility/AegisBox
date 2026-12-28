package com.aegisbox.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aegisbox.app.R
import com.aegisbox.app.ui.components.HostOverviewSheet
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.linux.InstanceDetailScreen
import com.aegisbox.app.ui.linux.LinuxTab
import com.aegisbox.app.ui.oci.ComposeEditorScreen
import com.aegisbox.app.ui.oci.ContainersTab
import com.aegisbox.app.ui.oci.OciContainerDetailScreen
import com.aegisbox.app.ui.oci.OciContainerFormScreen
import com.aegisbox.app.ui.oci.OciLogsScreen
import com.aegisbox.app.ui.settings.RegistrySettingsScreen
import com.aegisbox.app.ui.settings.SettingsTab
import com.aegisbox.app.ui.settings.SystemDiagnosticsScreen
import com.aegisbox.app.ui.theme.AegisBoxTheme
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.workspace.WorkspaceTab

sealed interface AegisRoute {
    data object Main : AegisRoute
    data class InstanceDetail(val id: Int) : AegisRoute
    data class OciContainerForm(val imageId: String? = null, val editingId: Int? = null) : AegisRoute
    data class OciContainerDetail(val id: Int) : AegisRoute
    data object ComposeEditor : AegisRoute
    data class OciLogs(val id: Int) : AegisRoute
    data object RegistrySettings : AegisRoute
    data object SystemDiagnostics : AegisRoute
}

@Composable
fun AegisBoxRoot(
    vm: AegisViewModel,
    onRequestNotificationPermission: () -> Unit = {},
    autoConnect: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var route by remember { mutableStateOf<AegisRoute>(AegisRoute.Main) }
    var showHostOverview by remember { mutableStateOf(false) }
    var composeDraft by remember { mutableStateOf("") }

    fun connectWithPermission() {
        onRequestNotificationPermission()
        vm.connectDaemon()
    }

    LaunchedEffect(autoConnect) {
        if (autoConnect && !state.daemonConnected && !state.busy) {
            connectWithPermission()
        }
    }

    LaunchedEffect(state.statusEventId) {
        if (state.statusEventId > 0L && state.statusBanner.isNotBlank()) {
            snackbarHostState.showSnackbar(state.statusBanner)
        }
    }

    BackHandler(enabled = route !is AegisRoute.Main) {
        if (route is AegisRoute.OciLogs) vm.closeOciLogs()
        route = AegisRoute.Main
    }

    AegisBoxTheme {
        if (showHostOverview) {
            HostOverviewSheet(
                state = state,
                onDismiss = { showHostOverview = false },
                onRefresh = { vm.refreshDaemonState() },
                onOpenDiagnostics = { route = AegisRoute.SystemDiagnostics },
            )
        }

        when (val active = route) {
            is AegisRoute.InstanceDetail -> {
                val cfg = state.configs.firstOrNull { it.id == active.id }
                if (cfg == null) {
                    LaunchedEffect(active.id) { route = AegisRoute.Main }
                } else {
                    InstanceDetailScreen(
                        cfg = cfg,
                        live = state.liveStatuses[cfg.id],
                        driverProfiles = state.driverProfiles,
                        daemonConnected = state.daemonConnected,
                        busy = state.busy,
                        onBack = { route = AegisRoute.Main },
                        onSetGpuMode = { vm.setInstanceGpuMode(cfg, it) },
                        onSetDriverProfile = { vm.setInstanceDriverProfile(cfg, it) },
                        onSetSudoPolicy = { vm.setInstanceSudoPolicy(cfg, it) },
                        onCopySudoToken = { vm.copySudoTokenToClipboard(context, cfg.id) },
                        onSetPowerProfile = { vm.setInstancePowerProfile(cfg, it) },
                        onToggleAutoStart = { vm.toggleInstanceAutoStart(cfg) },
                        onToggleOciCtl = { vm.toggleInstanceOciCtl(cfg) },
                        onCreateCheckpoint = { vm.createCheckpoint(cfg) },
                        onRollbackCheckpoint = { vm.rollbackCheckpoint(cfg) },
                        onCommitCheckpoint = { vm.commitCheckpoint(cfg) },
                        onSendSafFile = { uri -> vm.sendSafFileToExchange(cfg.id, uri) },
                        onTrim = { vm.trimInstance(cfg.id) },
                        onExportBackup = { uri -> vm.exportBackupViaSaf(cfg, uri) },
                        onDelete = {
                            vm.deleteInstance(cfg.id)
                            route = AegisRoute.Main
                        },
                    )
                }
            }

            is AegisRoute.OciContainerForm -> {
                val targetImage = active.imageId?.let { id -> state.ociImages.firstOrNull { it.id == id } }
                val targetCt = active.editingId?.let { id -> state.ociContainers.firstOrNull { it.id == id } }
                if (targetImage == null && targetCt == null) {
                    LaunchedEffect(active) { route = AegisRoute.Main }
                } else if (targetCt != null) {
                    var secretsResult by remember(targetCt.id) { mutableStateOf<Result<Map<String, String>>?>(null) }
                    LaunchedEffect(targetCt.id) {
                        secretsResult = vm.loadOciContainerSecretsResult(targetCt.id)
                    }
                    val loaded = secretsResult
                    if (loaded != null) {
                        OciContainerFormScreen(
                            image = null,
                            existing = targetCt,
                            existingSecrets = loaded.getOrDefault(emptyMap()),
                            secretsLoadError = loaded.exceptionOrNull()?.message,
                            volumes = state.ociVolumes,
                            allImages = state.ociImages,
                            daemonConnected = state.daemonConnected,
                            onBack = { route = AegisRoute.Main },
                            onCreateAndRun = {},
                            onSaveEdit = { updated, secrets, restartNow ->
                                vm.updateOciContainer(updated, secrets, restartNow)
                                route = AegisRoute.Main
                            },
                            onRecreateRootfs = { cfg, newImg, keepCmd ->
                                vm.recreateOciContainerRootfs(cfg, newImg, keepCustomCmd = keepCmd, restartAfter = true)
                                route = AegisRoute.Main
                            },
                        )
                    }
                } else if (targetImage != null) {
                    OciContainerFormScreen(
                        image = targetImage,
                        existing = null,
                        existingSecrets = emptyMap(),
                        secretsLoadError = null,
                        volumes = state.ociVolumes,
                        allImages = state.ociImages,
                        daemonConnected = state.daemonConnected,
                        onBack = { route = AegisRoute.Main },
                        onCreateAndRun = { form ->
                            vm.createAndRunOciContainer(
                                image = targetImage,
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
                            route = AegisRoute.Main
                        },
                        onSaveEdit = { _, _, _ -> },
                        onRecreateRootfs = { _, _, _ -> },
                    )
                }
            }

            is AegisRoute.OciContainerDetail -> {
                val ct = state.ociContainers.firstOrNull { it.id == active.id }
                if (ct == null) {
                    LaunchedEffect(active.id) { route = AegisRoute.Main }
                } else {
                    OciContainerDetailScreen(
                        ct = ct,
                        live = state.liveStatuses[ct.id],
                        daemonConnected = state.daemonConnected,
                        busy = state.busy,
                        onBack = { route = AegisRoute.Main },
                        onStart = { vm.startOciContainer(ct) },
                        onRestart = { vm.restartOciContainer(ct) },
                        onStop = { vm.stopOciContainer(ct.id) },
                        onShell = {
                            route = AegisRoute.Main
                            vm.attachTerminal(ct.id)
                        },
                        onLogs = {
                            vm.openOciLogs(ct.id)
                            route = AegisRoute.OciLogs(ct.id)
                        },
                        onEdit = { route = AegisRoute.OciContainerForm(editingId = ct.id) },
                        onTrim = { vm.trimOciContainer(ct.id) },
                        onDelete = {
                            vm.deleteOciContainer(ct.id)
                            route = AegisRoute.Main
                        },
                    )
                }
            }

            is AegisRoute.ComposeEditor -> {
                ComposeEditorScreen(
                    initialYaml = composeDraft,
                    daemonConnected = state.daemonConnected,
                    deployInProgress = state.composeDeployInProgress,
                    onBack = { route = AegisRoute.Main },
                    onReadYamlUri = { uri, cb -> vm.readComposeYamlViaSaf(uri, cb) },
                    onDeploy = { yaml ->
                        composeDraft = yaml
                        vm.deployComposeStack(yaml)
                        route = AegisRoute.Main
                    },
                    onCancelDeploy = { vm.cancelComposeDeploy() },
                )
            }

            is AegisRoute.OciLogs -> {
                val ctName = state.ociContainers.firstOrNull { it.id == active.id }?.name ?: "Container #${active.id}"
                OciLogsScreen(
                    containerId = active.id,
                    containerName = ctName,
                    logText = state.ociLogText,
                    onBack = {
                        vm.closeOciLogs()
                        route = AegisRoute.Main
                    },
                    onRefresh = { vm.openOciLogs(active.id) },
                    onExportLog = { uri -> vm.exportOciLogsViaSaf(active.id, uri) },
                )
            }

            is AegisRoute.RegistrySettings -> {
                RegistrySettingsScreen(
                    mirrors = state.ociMirrors,
                    creds = state.ociRegistryCreds,
                    onBack = { route = AegisRoute.Main },
                    onSaveMirrors = { vm.saveOciMirrors(it) },
                    onSaveCred = { h, u, p -> vm.saveRegistryCred(h, u, p) },
                    onDeleteCred = { vm.deleteRegistryCred(it) },
                )
            }

            is AegisRoute.SystemDiagnostics -> {
                SystemDiagnosticsScreen(
                    state = state,
                    onBack = { route = AegisRoute.Main },
                    onRunSelfTest = { vm.runIsolationSelfCheck(it) },
                    onLaunch3dGpuDemo = { vm.launch3dGpuDemo(it) },
                    onTestAudioBridge = { vm.testContainerAudio(it) },
                )
            }

            is AegisRoute.Main -> {
                AegisMainScaffold(
                    selectedTab = state.selectedTab,
                    daemonConnected = state.daemonConnected,
                    busy = state.busy,
                    snackbarHostState = snackbarHostState,
                    onSelectTab = { vm.selectTab(it) },
                    onConnect = { connectWithPermission() },
                    onOpenHostOverview = { showHostOverview = true },
                ) {
                    when (state.selectedTab) {
                        0 -> LinuxTab(
                            state = state,
                            onConnect = { connectWithPermission() },
                            onRefresh = { vm.refreshDaemonState() },
                            onDeployDistro = { d, n, gb -> vm.deployDistro(d, n, gb) },
                            onImportTarball = { uri, n, gb -> vm.importSafTarball(uri, n, gb) },
                            onImportBackup = { uri -> vm.importBackupViaSaf(uri) },
                            onStart = { vm.startInstance(it) },
                            onStop = { vm.stopInstance(it) },
                            onDesktop = { vm.openDesktopTab(it) },
                            onTerminal = { vm.attachTerminal(it) },
                            onOpenDetails = { route = AegisRoute.InstanceDetail(it) },
                            onSendSafFile = { id, uri -> vm.sendSafFileToExchange(id, uri) },
                            onToggleFreeze = { id, frozen -> vm.toggleFreeze(id, frozen) },
                            onDelete = { vm.deleteInstance(it) },
                        )
                        1 -> ContainersTab(
                            state = state,
                            onOpenCompose = { route = AegisRoute.ComposeEditor },
                            onOpenRegistries = { route = AegisRoute.RegistrySettings },
                            onCancelComposeDeploy = { vm.cancelComposeDeploy() },
                            onPullImage = { vm.pullOciImage(it) },
                            onImportArchive = { vm.importOciArchiveViaSaf(it) },
                            onCreateVolume = { n, gb -> vm.createNamedVolume(n, gb) },
                            onStartPod = { vm.startPod(it) },
                            onStopPod = { vm.stopPod(it) },
                            onDeletePod = { vm.deletePod(it) },
                            onRunImage = { img -> route = AegisRoute.OciContainerForm(imageId = img.id) },
                            onDeleteImage = { vm.deleteOciImage(it) },
                            onDeleteVolume = { vm.deleteNamedVolume(it) },
                            onStartContainer = { vm.startOciContainer(it) },
                            onRestartContainer = { vm.restartOciContainer(it) },
                            onStopContainer = { vm.stopOciContainer(it) },
                            onOpenContainerDetail = { route = AegisRoute.OciContainerDetail(it) },
                            onEditContainer = { ct -> route = AegisRoute.OciContainerForm(editingId = ct.id) },
                            onTrimContainer = { vm.trimOciContainer(it) },
                            onViewLogs = { id ->
                                vm.openOciLogs(id)
                                route = AegisRoute.OciLogs(id)
                            },
                            onShell = { vm.attachTerminal(it) },
                            onDeleteContainer = { vm.deleteOciContainer(it) },
                        )
                        2 -> WorkspaceTab(
                            vm = vm,
                            state = state,
                            onSelectMode = { vm.selectWorkspaceMode(it) },
                            onAttachTerminal = { vm.attachTerminal(it) },
                            onSendTerminal = { vm.sendTerminalBytes(it) },
                            onClearTerminal = { vm.clearTerminal() },
                        )
                        else -> SettingsTab(
                            state = state,
                            onSetVpnProxyMode = { vm.setVpnProxyMode(it) },
                            onSetScreenOffFreezeDelay = { vm.setScreenOffFreezeDelay(it) },
                            onToggleBootAutoStart = { vm.toggleBootAutoStartGlobal() },
                            onResetBootBreaker = { vm.resetBootCircuitBreaker() },
                            onImportDriver = { vm.importDriverOverlayViaSaf(it) },
                            onDeleteDriver = { vm.deleteDriverProfile(it) },
                            onOpenRegistries = { route = AegisRoute.RegistrySettings },
                            onOpenDiagnostics = { route = AegisRoute.SystemDiagnostics },
                            onTracelessUninstall = {
                                vm.prepareTracelessUninstall { delIntent ->
                                    context.startActivity(delIntent)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AegisMainScaffold(
    selectedTab: Int,
    daemonConnected: Boolean,
    busy: Boolean,
    snackbarHostState: SnackbarHostState,
    onSelectTab: (Int) -> Unit,
    onConnect: () -> Unit,
    onOpenHostOverview: () -> Unit,
    content: @Composable () -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(text = stringResource(R.string.app_name), fontSize = 20.sp) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
                actions = {
                    StatusPill(
                        modifier = Modifier.testTag("daemon_status_pill"),
                        text = if (daemonConnected) stringResource(R.string.status_online)
                        else stringResource(R.string.status_offline),
                        color = if (daemonConnected) AegisColors.Emerald else AegisColors.Amber,
                        onClick = { if (daemonConnected) onOpenHostOverview() else onConnect() },
                    )
                    Spacer(Modifier.width(12.dp))
                },
            )
        },
        bottomBar = {
            NavigationBar(
                modifier = Modifier.testTag("aegis_bottom_nav"),
                containerColor = AegisColors.Surface,
            ) {
                val navItems = listOf(
                    Triple(0, Icons.Rounded.Computer, stringResource(R.string.nav_linux)),
                    Triple(1, Icons.Rounded.ViewInAr, stringResource(R.string.nav_containers)),
                    Triple(2, Icons.Rounded.Terminal, stringResource(R.string.nav_workspace)),
                    Triple(3, Icons.Rounded.Settings, stringResource(R.string.nav_settings)),
                )
                navItems.forEach { (idx, icon, label) ->
                    NavigationBarItem(
                        modifier = Modifier.testTag("nav_tab_$idx"),
                        selected = selectedTab == idx,
                        onClick = { onSelectTab(idx) },
                        icon = { Icon(imageVector = icon, contentDescription = label) },
                        label = {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (busy) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = AegisColors.Emerald,
                    trackColor = AegisColors.Surface,
                )
            }
            if (!daemonConnected) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AegisColors.Amber.copy(alpha = 0.14f))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.daemon_offline_banner),
                        modifier = Modifier.weight(1f),
                        color = AegisColors.Amber,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Button(
                        onClick = onConnect,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AegisColors.Emerald,
                            contentColor = AegisColors.Bg,
                        ),
                    ) {
                        Text(stringResource(R.string.action_connect), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                content()
            }
        }
    }
}
