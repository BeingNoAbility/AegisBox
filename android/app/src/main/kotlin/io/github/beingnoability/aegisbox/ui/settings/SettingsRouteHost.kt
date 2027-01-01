package io.github.beingnoability.aegisbox.ui.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppUpdateChecker
import io.github.beingnoability.aegisbox.ui.AegisRoute
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.AppUpdateUiState
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.TracelessUninstallCoordinator
import io.github.beingnoability.aegisbox.ui.TurnipRuntimeUiState

@Composable
internal fun SettingsTabHost(
    vm: AegisViewModel,
    state: AegisUiState,
    updateState: AppUpdateUiState,
    onPushRoute: (AegisRoute) -> Unit,
    onShowMessage: (String) -> Unit,
    turnipState: TurnipRuntimeUiState = TurnipRuntimeUiState(),
    supportsOfficialTurnip: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
) {
    val context = LocalContext.current
    val browserErrText = stringResource(R.string.settings_update_browser_error)
    val uninstallCancelledText = stringResource(R.string.msg_uninstall_cancelled)
    val uninstallFallbackText = stringResource(R.string.msg_uninstall_fallback_app_info)
    val uninstallLaunchFailedText = stringResource(R.string.msg_uninstall_launch_failed)
    var lastWipeHadResiduals by remember { mutableStateOf(false) }
    val uninstallLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        handleUninstallActivityResult(
            resultCode = result.resultCode,
            hadResidualFiles = lastWipeHadResiduals,
            onCancelled = { onShowMessage(uninstallCancelledText) },
            onFallbackToAppInfo = {
                launchUninstallAppInfoFallback(
                    context = context,
                    fallbackMsg = uninstallFallbackText,
                    failedMsg = uninstallLaunchFailedText,
                    onShowMessage = onShowMessage,
                )
            },
        )
    }
    SettingsTab(
        state = state,
        scrollState = scrollState,
        onSetThemeMode = { vm.setThemeMode(it) },
        onSetAppLanguage = { vm.setAppLanguage(it) },
        onOpenDesktopDisplay = { onPushRoute(AegisRoute.DesktopDisplaySettings) },
        onOpenInputSettings = { onPushRoute(AegisRoute.InputSettings) },
        onOpenPowerSettings = { onPushRoute(AegisRoute.PowerSettings) },
        onOpenRegistries = { onPushRoute(AegisRoute.RegistrySettings) },
        onOpenGraphicsDrivers = { onPushRoute(AegisRoute.GraphicsDriversSettings) },
        onOpenDiagnostics = { onPushRoute(AegisRoute.SystemDiagnostics) },
        onTracelessUninstall = {
            vm.prepareTracelessUninstall { payload ->
                lastWipeHadResiduals = !payload.wipeResult.allDeleted
                val launched = try {
                    if (context.findHostActivity() != null) {
                        uninstallLauncher.launch(payload.deleteIntent)
                    } else {
                        val fallbackNewTask = TracelessUninstallCoordinator.buildUninstallIntent(
                            packageName = context.packageName,
                            forActivityResult = false,
                        )
                        context.startActivity(fallbackNewTask)
                    }
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
                if (!launched) {
                    launchUninstallAppInfoFallback(
                        context = context,
                        fallbackMsg = uninstallFallbackText,
                        failedMsg = uninstallLaunchFailedText,
                        onShowMessage = onShowMessage,
                    )
                }
            }
        },
        updateState = updateState,
        onCheckForUpdates = { vm.checkForUpdates() },
        onOpenReleasePage = { url ->
            if (AppUpdateChecker.isTrustedReleaseUrl(url)) {
                val ok = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.isSuccess
                if (!ok) onShowMessage(browserErrText)
            }
        },
        turnipInstalled = turnipState.installed,
        supportsOfficialTurnip = supportsOfficialTurnip,
    )
}

@Composable
internal fun SettingsRouteHost(
    route: AegisRoute,
    vm: AegisViewModel,
    state: AegisUiState,
    mirrorSpeedState: DistroMirrorSpeedUiState,
    onBack: () -> Unit,
    onPushRoute: (AegisRoute) -> Unit,
    onShowMessage: (String) -> Unit,
    turnipState: TurnipRuntimeUiState = TurnipRuntimeUiState(),
    supportsOfficialTurnip: Boolean = false,
) {
    when (route) {
        is AegisRoute.DesktopDisplaySettings -> {
            DesktopDisplaySettingsScreen(
                state = state,
                onBack = onBack,
                onSetDesktopCanvasOrientation = { vm.setDesktopCanvasOrientation(it) },
                onSetDesktopAspectMode = { vm.setDesktopAspectMode(it) },
                onSetDesktopDisplayScale = { vm.setDesktopDisplayScale(it) },
                onSetDesktopCutoutSafeArea = { vm.setDesktopCutoutSafeArea(it) },
                onSetDesktopFullscreenOrientation = { vm.setDesktopFullscreenOrientation(it) },
                onSetDesktopAutoFullscreen = { vm.setDesktopAutoFullscreen(it) },
                onSetDesktopKeepScreenOn = { vm.setDesktopKeepScreenOn(it) },
                onSetDesktopHudStyle = { vm.setDesktopHudStyle(it) },
                onToggleDesktopHudQuickAction = { vm.toggleDesktopHudQuickAction(it) },
                onResetDesktopHudAnchor = { vm.resetDesktopHudAnchor() },
                onResetDesktopHudQuickActions = { vm.resetDesktopHudQuickActions() },
                onShowMessage = onShowMessage,
            )
        }

        is AegisRoute.InputSettings -> {
            InputSettingsScreen(
                state = state,
                onBack = onBack,
                onOpenExtraKeyEditor = { target -> onPushRoute(AegisRoute.ExtraKeyEditor(target)) },
                onSetTerminalFontSizeSp = { vm.setTerminalFontSizeSp(it) },
                onSetDesktopInputMode = { vm.setDesktopInputMode(it) },
                onSetDesktopTouchSensitivity = { vm.setDesktopTouchSensitivity(it) },
                onSetDesktopNaturalScroll = { vm.setDesktopNaturalScroll(it) },
                onSetDesktopZeroLatencyTap = { vm.setDesktopZeroLatencyTap(it) },
                onSetDesktopThreeFingerTap = { vm.setDesktopThreeFingerTap(it) },
                onSetDesktopTouchPinchMode = { vm.setDesktopTouchPinchMode(it) },
                onSetDesktopAutoCaptureExternalInput = { vm.setDesktopAutoCaptureExternalInput(it) },
            )
        }

        is AegisRoute.PowerSettings -> {
            PowerSettingsScreen(
                state = state,
                onBack = onBack,
                onSetScreenOffFreezeDelay = { vm.setScreenOffFreezeDelay(it) },
                onToggleBootAutoStart = { vm.toggleBootAutoStartGlobal() },
                onResetBootBreaker = { vm.resetBootCircuitBreaker() },
            )
        }

        is AegisRoute.GraphicsDriversSettings -> {
            LaunchedEffect(Unit) { vm.refreshTurnipStatus() }
            GraphicsDriversSettingsScreen(
                state = state,
                onBack = onBack,
                onImportDriver = { vm.importDriverOverlayViaSaf(it) },
                onDeleteDriver = { vm.deleteDriverProfile(it) },
                turnipState = turnipState,
                supportsOfficialTurnip = supportsOfficialTurnip,
                onDownloadTurnip = { vm.downloadOfficialTurnip() },
                onCancelTurnip = { vm.cancelTurnipDownload() },
                onCheckTurnipUpdate = { vm.checkTurnipUpdate() },
                onRemoveTurnip = { vm.removeOfficialTurnip() },
            )
        }

        is AegisRoute.RegistrySettings -> {
            val transparentNetActive = state.netRelayActive &&
                state.probeJson?.optBoolean("has_netns_tproxy", false) == true
            RegistrySettingsScreen(
                mirrors = state.ociMirrors,
                creds = state.ociRegistryCreds,
                defaultDistroMirrorId = state.defaultDistroMirrorId,
                deviceArch = state.deviceArch,
                mirrorSpeedState = mirrorSpeedState,
                onBack = onBack,
                onSaveMirrors = { vm.saveOciMirrors(it) },
                onSaveCred = { h, u, p -> vm.saveRegistryCred(h, u, p) },
                onDeleteCred = { vm.deleteRegistryCred(it) },
                onLoadCachedMirrorSpeeds = { vm.loadCachedMirrorSpeeds(null) },
                onRunMirrorSpeedTest = { vm.runMirrorSpeedTest(null) },
                onCancelMirrorSpeedTest = { vm.cancelMirrorSpeedTest() },
                onSetDefaultDistroMirror = { vm.setDefaultDistroMirror(it) },
                vpnProxyMode = state.vpnProxyMode,
                transparentNetActive = transparentNetActive,
                onSetVpnProxyMode = { vm.setVpnProxyMode(it) },
            )
        }

        is AegisRoute.SystemDiagnostics -> {
            SystemDiagnosticsScreen(
                state = state,
                onBack = onBack,
                onRunSelfTest = { vm.runIsolationSelfCheck(it) },
                onLaunch3dGpuDemo = { vm.launch3dGpuDemo(it) },
                onTestAudioBridge = { vm.testContainerAudio(it) },
                onShowMessage = onShowMessage,
            )
        }

        is AegisRoute.ExtraKeyEditor -> {
            ExtraKeyEditorScreen(
                initialTarget = route.initialTarget,
                terminalLayout = state.resolvedTerminalExtraKeys(),
                desktopLayout = state.resolvedDesktopExtraKeys(),
                shareLayout = state.shareExtraKeysLayout,
                onBack = onBack,
                onSaveLayout = { t, cfg -> vm.saveExtraKeysLayout(t, cfg) },
                onSaveRawJson = { t, raw -> vm.saveExtraKeysRawJson(t, raw) },
                onSetShareLayout = { vm.setShareExtraKeysLayout(it) },
                onResetDefault = { vm.resetExtraKeysLayout(it) },
            )
        }

        else -> Unit
    }
}

internal fun handleUninstallActivityResult(
    resultCode: Int,
    hadResidualFiles: Boolean,
    onCancelled: () -> Unit,
    onFallbackToAppInfo: () -> Unit,
) {
    when (resultCode) {
        Activity.RESULT_OK -> Unit
        Activity.RESULT_CANCELED -> {
            if (!hadResidualFiles) onCancelled()
        }
        else -> onFallbackToAppInfo()
    }
}

internal fun Context.findHostActivity(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return cur as? Activity
}

private fun launchUninstallAppInfoFallback(
    context: Context,
    fallbackMsg: String,
    failedMsg: String,
    onShowMessage: (String) -> Unit,
) {
    val fallbackIntent = TracelessUninstallCoordinator.buildAppDetailsFallbackIntent(context.packageName)
    val ok = runCatching { context.startActivity(fallbackIntent) }.isSuccess
    onShowMessage(if (ok) fallbackMsg else failedMsg)
}
