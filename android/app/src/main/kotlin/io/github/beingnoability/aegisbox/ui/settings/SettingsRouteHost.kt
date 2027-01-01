package io.github.beingnoability.aegisbox.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppUpdateChecker
import io.github.beingnoability.aegisbox.ui.AegisRoute
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.AegisViewModel
import io.github.beingnoability.aegisbox.ui.AppUpdateUiState
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState

@Composable
internal fun SettingsTabHost(
    vm: AegisViewModel,
    state: AegisUiState,
    updateState: AppUpdateUiState,
    onPushRoute: (AegisRoute) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val browserErrText = stringResource(R.string.settings_update_browser_error)
    SettingsTab(
        state = state,
        onSetThemeMode = { vm.setThemeMode(it) },
        onSetAppLanguage = { vm.setAppLanguage(it) },
        onOpenDesktopDisplay = { onPushRoute(AegisRoute.DesktopDisplaySettings) },
        onOpenInputSettings = { onPushRoute(AegisRoute.InputSettings) },
        onOpenPowerSettings = { onPushRoute(AegisRoute.PowerSettings) },
        onOpenRegistries = { onPushRoute(AegisRoute.RegistrySettings) },
        onOpenGraphicsDrivers = { onPushRoute(AegisRoute.GraphicsDriversSettings) },
        onOpenDiagnostics = { onPushRoute(AegisRoute.SystemDiagnostics) },
        onTracelessUninstall = {
            vm.prepareTracelessUninstall { delIntent ->
                context.startActivity(delIntent)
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
            GraphicsDriversSettingsScreen(
                state = state,
                onBack = onBack,
                onImportDriver = { vm.importDriverOverlayViaSaf(it) },
                onDeleteDriver = { vm.deleteDriverProfile(it) },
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
