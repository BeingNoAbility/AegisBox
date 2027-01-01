package io.github.beingnoability.aegisbox.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppUpdateChecker
import io.github.beingnoability.aegisbox.ui.components.HostOverviewSheet
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.linux.LinuxTab
import io.github.beingnoability.aegisbox.ui.linux.ShareToExchangeSheetHost
import io.github.beingnoability.aegisbox.ui.oci.ComposeEditorScreen
import io.github.beingnoability.aegisbox.ui.oci.ContainersTab
import io.github.beingnoability.aegisbox.ui.oci.OciContainerDetailScreen
import io.github.beingnoability.aegisbox.ui.oci.OciContainerFormScreen
import io.github.beingnoability.aegisbox.ui.oci.OciLogsScreen
import io.github.beingnoability.aegisbox.ui.settings.ExtraKeyEditorScreen
import io.github.beingnoability.aegisbox.ui.settings.RegistrySettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.settings.SystemDiagnosticsScreen
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.isAegisDarkTheme
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.WorkspaceTab

sealed interface AegisRoute {
    data object Main : AegisRoute
    data class InstanceDetail(val id: Int) : AegisRoute
    data class OciContainerForm(val imageId: String? = null, val editingId: Int? = null) : AegisRoute
    data class OciContainerDetail(val id: Int) : AegisRoute
    data object ComposeEditor : AegisRoute
    data class OciLogs(val id: Int) : AegisRoute
    data object RegistrySettings : AegisRoute
    data object SystemDiagnostics : AegisRoute
    data class ExtraKeyEditor(val initialTarget: String = "terminal") : AegisRoute
}

@Composable
fun AegisBoxRoot(
    vm: AegisViewModel,
    onRequestNotificationPermission: () -> Unit = {},
    autoConnect: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val desktopState by vm.desktopState.collectAsStateWithLifecycle()
    val mirrorSpeedState by vm.mirrorSpeedState.collectAsStateWithLifecycle()
    val sshStates by vm.sshStates.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val rootScope = rememberCoroutineScope()
    var route by remember { mutableStateOf<AegisRoute>(AegisRoute.Main) }
    var showHostOverview by remember { mutableStateOf(false) }
    var composeDraft by remember { mutableStateOf("") }

    val isDesktopActive = route is AegisRoute.Main && state.selectedTab == 2 && state.workspaceMode == 1
    val isDesktopFullscreen = isDesktopActive && desktopState.desktopFullscreen
    val isDesktopFullscreenActive = isDesktopFullscreen && desktopState.activeExternalDisplayId == null
    val effectiveFullscreenOrientation = desktopState.sessionOrientationOverride
        ?: DesktopOrientationMode.fromId(state.desktopFullscreenOrientation, DesktopOrientationMode.LANDSCAPE)

    fun connectWithPermission() {
        onRequestNotificationPermission()
        vm.connectDaemon()
    }

    LaunchedEffect(autoConnect) {
        if (autoConnect && !state.daemonConnected && !state.busy) {
            connectWithPermission()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isResumed = true
                vm.refreshLiveTelemetry()
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                isResumed = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isTelemetryVisibleRoute = (route is AegisRoute.Main && state.selectedTab in 0..1) ||
        route is AegisRoute.InstanceDetail ||
        route is AegisRoute.OciContainerDetail ||
        route is AegisRoute.SystemDiagnostics
    val hasActiveInstance = state.liveStatuses.values.any { it.state != "Stopped" }
    LaunchedEffect(route, state.daemonConnected) {
        if (state.daemonConnected && isTelemetryVisibleRoute) {
            vm.refreshLiveTelemetry()
        }
    }
    LaunchedEffect(isResumed, state.daemonConnected, hasActiveInstance, isTelemetryVisibleRoute) {
        if (!isResumed || !state.daemonConnected || !hasActiveInstance || !isTelemetryVisibleRoute) return@LaunchedEffect
        while (true) {
            delay(5_000L)
            vm.refreshLiveTelemetry()
        }
    }

    LaunchedEffect(state.statusEventId) {
        val eventId = state.statusEventId
        val banner = state.statusBanner
        if (eventId > 0L && banner != null) {
            val bannerText = banner.resolve(context)
            vm.consumeStatusBanner(eventId)
            if (bannerText.isNotBlank()) {
                snackbarHostState.showSnackbar(bannerText)
            }
        }
    }

    BackHandler(enabled = route !is AegisRoute.Main || isDesktopFullscreen) {
        if (isDesktopFullscreen) {
            vm.setDesktopFullscreen(false)
        } else {
            if (route is AegisRoute.OciLogs) vm.closeOciLogs()
            route = AegisRoute.Main
        }
    }

    AegisBoxTheme(themeMode = state.themeMode, immersive = isDesktopFullscreen) {
        val darkTheme = isAegisDarkTheme(state.themeMode)
        ImmersiveSystemBarsEffect(immersive = isDesktopFullscreen, darkTheme = darkTheme)
        DesktopOrientationEffect(
            isDesktopActive = isDesktopFullscreenActive,
            effectiveMode = effectiveFullscreenOrientation,
        )
        Box(modifier = Modifier.fillMaxSize()) {
        ShareToExchangeSheetHost(vm = vm, state = state, onConnect = { connectWithPermission() })
        if (showHostOverview) {
            HostOverviewSheet(
                state = state,
                onDismiss = { showHostOverview = false },
                onRefresh = { vm.refreshHostOverview() },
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
                        onToggleClipboardSync = { enabled -> vm.updateInstanceClipboardSync(cfg.id, enabled) },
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
                        diskUsage = state.instanceDiskUsage[cfg.id],
                        hostStorage = state.hostStorage,
                        commitNeedsBaseExpand = cfg.id in state.commitNeedsBaseExpandIds,
                        onResizeDisk = { newGb -> vm.resizeInstanceDisk(cfg, newGb) },
                        desktopState = desktopState,
                        onProbeDesktops = { vm.probeDesktopEnvironments(cfg.id) },
                        onSaveDefaultDesktop = { vm.setDefaultDesktopProfileOnly(cfg, it) },
                        onInstallOrSwitchDesktop = { profileId, openAfter ->
                            vm.installOrSwitchDesktopProfile(cfg, profileId, openAfter) {
                                route = AegisRoute.Main
                            }
                        },
                        onCancelDesktopInstall = { vm.cancelDesktopInstall(cfg.id) },
                        exchangeFiles = state.exchangeFilesByInstance[cfg.id].orEmpty(),
                        exchangeFilesLoading = state.exchangeFilesLoadingInstanceId == cfg.id,
                        exchangeFilesError = state.exchangeFilesErrorByInstance[cfg.id],
                        onListExchangeFiles = { vm.listExchangeFiles(cfg.id) },
                        onExportExchangeFile = { name, uri -> vm.exportExchangeFileToUri(cfg.id, name, uri) },
                        deviceArch = state.deviceArch,
                        defaultDistroMirrorId = state.defaultDistroMirrorId,
                        mirrorSpeedState = mirrorSpeedState,
                        onLoadCachedMirrorSpeeds = { vm.loadCachedMirrorSpeeds(it) },
                        onRunMirrorSpeedTest = { d, custom -> vm.runMirrorSpeedTest(d, custom) },
                        onCancelMirrorSpeedTest = { vm.cancelMirrorSpeedTest() },
                        onSetInstanceMirror = { mId, custom -> vm.setInstanceMirror(cfg, mId, custom) },
                        sshState = sshStates[cfg.id] ?: InstanceSshLiveState(),
                        usedSshPorts = remember(cfg.id, state.configs, state.ociContainers) { vm.usedSshPortsExcluding(cfg.id) },
                        onProbeSsh = { vm.probeInstanceSsh(cfg) },
                        onGenerateSshKeyPair = { vm.generateSshKeyPair() },
                        onSaveAndApplySsh = { ssh -> vm.saveAndApplyInstanceSsh(cfg, ssh) },
                        onStopSsh = { vm.stopInstanceSsh(cfg) },
                        localeApplying = cfg.id in state.localeApplyingInstanceIds,
                        onSetGuestLocale = { vm.setInstanceGuestLocale(cfg, it) },
                        onApplyLocalePackages = { vm.applyInstanceLocalePackages(cfg) },
                        hostHasIpv6 = state.hostHasIpv6 && (state.probeJson?.optBoolean("has_netns_tproxy_v6", true) != false),
                        onSetNetworkMode = { vm.updateInstanceNetworkMode(cfg.id, it) },
                        onShowMessage = { msg ->
                            rootScope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(msg)
                            }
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
                            hostStorage = state.hostStorage,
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
                        hostStorage = state.hostStorage,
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
                val ctName = state.ociContainers.firstOrNull { it.id == active.id }?.name
                    ?: stringResource(R.string.oci_container_fallback_name, active.id)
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
                    defaultDistroMirrorId = state.defaultDistroMirrorId,
                    deviceArch = state.deviceArch,
                    mirrorSpeedState = mirrorSpeedState,
                    onBack = { route = AegisRoute.Main },
                    onSaveMirrors = { vm.saveOciMirrors(it) },
                    onSaveCred = { h, u, p -> vm.saveRegistryCred(h, u, p) },
                    onDeleteCred = { vm.deleteRegistryCred(it) },
                    onLoadCachedMirrorSpeeds = { vm.loadCachedMirrorSpeeds(null) },
                    onRunMirrorSpeedTest = { vm.runMirrorSpeedTest(null) },
                    onCancelMirrorSpeedTest = { vm.cancelMirrorSpeedTest() },
                    onSetDefaultDistroMirror = { vm.setDefaultDistroMirror(it) },
                )
            }

            is AegisRoute.SystemDiagnostics -> {
                SystemDiagnosticsScreen(
                    state = state,
                    onBack = { route = AegisRoute.Main },
                    onRunSelfTest = { vm.runIsolationSelfCheck(it) },
                    onLaunch3dGpuDemo = { vm.launch3dGpuDemo(it) },
                    onTestAudioBridge = { vm.testContainerAudio(it) },
                    onShowMessage = { msg ->
                        rootScope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(msg)
                        }
                    },
                )
            }

            is AegisRoute.ExtraKeyEditor -> {
                ExtraKeyEditorScreen(
                    initialTarget = active.initialTarget,
                    terminalLayout = state.resolvedTerminalExtraKeys(),
                    desktopLayout = state.resolvedDesktopExtraKeys(),
                    shareLayout = state.shareExtraKeysLayout,
                    onBack = { route = AegisRoute.Main },
                    onSaveLayout = { t, cfg -> vm.saveExtraKeysLayout(t, cfg) },
                    onSaveRawJson = { t, raw -> vm.saveExtraKeysRawJson(t, raw) },
                    onSetShareLayout = { vm.setShareExtraKeysLayout(it) },
                    onResetDefault = { vm.resetExtraKeysLayout(it) },
                )
            }

            is AegisRoute.Main -> {
                AegisMainScaffold(
                    selectedTab = state.selectedTab,
                    daemonConnected = state.daemonConnected,
                    busy = state.busy,
                    busyProgress = state.busyProgress,
                    busyLabel = state.busyLabel,
                    canCancelBusy = state.canCancelBusy,
                    snackbarHostState = null,
                    onSelectTab = { vm.selectTab(it) },
                    onConnect = { connectWithPermission() },
                    onOpenHostOverview = { showHostOverview = true },
                    onCancelBusy = { vm.cancelBusyOperation() },
                    hideChrome = isDesktopFullscreen,
                ) {
                    when (state.selectedTab) {
                        0 -> LinuxTab(
                            state = state,
                            mirrorSpeedState = mirrorSpeedState,
                            onConnect = { connectWithPermission() },
                            onRefresh = { vm.refreshDaemonState() },
                            onDeployDistro = { d, n, gb, de, mId, customUrl, ssh, loc ->
                                vm.deployDistro(d, n, gb, de, mId, customUrl, ssh, loc)
                            },
                            onLoadCachedMirrorSpeeds = { vm.loadCachedMirrorSpeeds(it) },
                            onRunMirrorSpeedTest = { d, custom -> vm.runMirrorSpeedTest(d, custom) },
                            onCancelMirrorSpeedTest = { vm.cancelMirrorSpeedTest() },
                            onImportTarball = { uri, n, gb, de, loc -> vm.importSafTarball(uri, n, gb, de, loc) },
                            onImportBackup = { uri -> vm.importBackupViaSaf(uri) },
                            onStart = { vm.startInstance(it) },
                            onStop = { vm.stopInstance(it) },
                            onDesktop = { vm.openDesktopTab(it) },
                            onTerminal = { vm.attachTerminal(it) },
                            onOpenDetails = { route = AegisRoute.InstanceDetail(it) },
                            onSendSafFile = { id, uri -> vm.sendSafFileToExchange(id, uri) },
                            onListExchangeFiles = { id -> vm.listExchangeFiles(id) },
                            onExportExchangeFile = { id, name, uri -> vm.exportExchangeFileToUri(id, name, uri) },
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
                            onResizeVolume = { vol, newGb -> vm.resizeNamedVolume(vol, newGb) },
                            onTrimVolume = { vol -> vm.trimNamedVolume(vol) },
                        )
                        2 -> WorkspaceTab(
                            vm = vm,
                            state = state,
                            onSelectMode = { vm.selectWorkspaceMode(it) },
                            onOpenExtraKeyEditor = { target -> route = AegisRoute.ExtraKeyEditor(target) },
                        )
                        else -> {
                            val browserErrText = stringResource(R.string.settings_update_browser_error)
                            SettingsTab(
                                state = state,
                                onSetThemeMode = { vm.setThemeMode(it) },
                                onSetAppLanguage = { vm.setAppLanguage(it) },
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
                                onOpenExtraKeyEditor = { target -> route = AegisRoute.ExtraKeyEditor(target) },
                                onSetDesktopInputMode = { vm.setDesktopInputMode(it) },
                                onSetDesktopTouchSensitivity = { vm.setDesktopTouchSensitivity(it) },
                                onSetDesktopNaturalScroll = { vm.setDesktopNaturalScroll(it) },
                                onSetDesktopZeroLatencyTap = { vm.setDesktopZeroLatencyTap(it) },
                                onSetDesktopThreeFingerTap = { vm.setDesktopThreeFingerTap(it) },
                                onSetDesktopCutoutSafeArea = { vm.setDesktopCutoutSafeArea(it) },
                                onSetDesktopAutoFullscreen = { vm.setDesktopAutoFullscreen(it) },
                                onSetDesktopCanvasOrientation = { vm.setDesktopCanvasOrientation(it) },
                                onSetDesktopFullscreenOrientation = { vm.setDesktopFullscreenOrientation(it) },
                                updateState = updateState,
                                onCheckForUpdates = { vm.checkForUpdates() },
                                onOpenReleasePage = { url ->
                                    if (AppUpdateChecker.isTrustedReleaseUrl(url)) {
                                        val ok = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.isSuccess
                                        if (!ok) {
                                            rootScope.launch { snackbarHostState.showSnackbar(browserErrText) }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val hasBottomNav = route is AegisRoute.Main && !isDesktopFullscreen && LocalConfiguration.current.screenWidthDp < 600
        val hasLinuxFab = route is AegisRoute.Main && !isDesktopFullscreen && state.selectedTab == 0 && state.configs.isNotEmpty()
        val snackbarBottomClearance =
            (if (hasBottomNav && !imeVisible) 84.dp else 0.dp) +
            (if (hasLinuxFab && !imeVisible) 76.dp else 0.dp)
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(bottom = snackbarBottomClearance),
        ) { data ->
            Snackbar(
                snackbarData = data,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
                actionColor = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(AegisRadius.control),
            )
        }
        }
    }
}
