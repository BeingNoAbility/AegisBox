package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.ExternalMonitorInfo
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.PendingShareBatch
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopGestureConfig
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudActionId
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopInputMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopTouchPinchMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopViewportState
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyDefaults
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyLayoutConfig
import io.github.beingnoability.aegisbox.ui.workspace.ThreeFingerTapAction
import io.github.beingnoability.aegisbox.ui.workspace.parseExtraKeyLayoutJson
import org.json.JSONObject

/** Deterministic 4-stage graphical desktop pre-warm lifecycle. */
enum class DesktopBootPhase(val progress: Float) {
    IDLE(0f),
    CONNECTING_DISPLAY(0.20f),
    CHECKING_ENV(0.35f),
    INSTALLING_DESKTOP(0.36f),
    STARTING_DESKTOP(0.85f),
    READY(1.0f),
    FAILED(0f),
}

/**
 * Isolated high-frequency desktop/presenter telemetry state so 60/120Hz FPS & pointer
 * updates never force unrelated tabs/cards to recompose.
 */
data class DesktopUiState(
    val desktopInstanceId: Int? = null,
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val desktopDpi: Int = DesktopDisplayScale.DEFAULT.dpi,
    val desktopCursorSize: Int = DesktopDisplayScale.DEFAULT.cursorSize,
    val surfaceViewWidth: Int = 0,
    val surfaceViewHeight: Int = 0,
    val refDisplayLongPx: Int = 0,
    val refDisplayShortPx: Int = 0,
    val desktopConnected: Boolean = false,
    val desktopFullscreen: Boolean = false,
    val sessionOrientationOverride: DesktopOrientationMode? = null,
    val showFpsOverlay: Boolean = false,
    val resolutionPreset: String = "auto", // Legacy alias kept in sync with aspectMode
    val aspectMode: String = DesktopAspectMode.AUTO_FIT.id,
    val displayScale: String = DesktopDisplayScale.DEFAULT.id,
    val canvasOrientation: String = DesktopCanvasOrientation.LANDSCAPE.id,
    val inputMode: String = DesktopInputMode.TRACKPAD.id,
    val cutoutSafeArea: Boolean = false,
    val keepScreenOn: Boolean = false,
    val viewportState: DesktopViewportState = DesktopViewportState(),
    val gpuTrackLabel: UiText = UiText.Res(R.string.desktop_gpu_standby),
    val gpuName: String = "",
    val desktopFps: Int = 0,
    val desktopTotalFrames: Int = 0,
    val desktopStatus: UiText = UiText.Res(R.string.desktop_status_idle),
    val desktopBootPhase: DesktopBootPhase = DesktopBootPhase.IDLE,
    val desktopBootError: UiText? = null,
    val activeDesktopProfile: String = DesktopProfiles.DEFAULT_ID,
    val desktopInstallInstanceId: Int? = null,
    val desktopInstallProfileId: String? = null,
    val desktopInstallStage: DesktopInstallStage? = null,
    val desktopInstallProgress: Float = 0f,
    val desktopInstallPkgCount: Int = 0,
    val desktopInstallDetail: String = "",
    val desktopInstallLogs: List<String> = emptyList(),
    val desktopInstallLogsByInstance: Map<Int, List<String>> = emptyMap(),
    val desktopInstallCancellable: Boolean = false,
    val desktopInstallErrorByInstance: Map<Int, UiText> = emptyMap(),
    val probingDesktopInstanceId: Int? = null,
    val installedDesktopProfilesByInstance: Map<Int, Set<String>> = emptyMap(),
    val guestFreeMbByInstance: Map<Int, Long> = emptyMap(),
    val guestPackageManagerByInstance: Map<Int, String> = emptyMap(),
    val touchpadMode: Boolean = true,
    val pointerX: Int = 640,
    val pointerY: Int = 360,
    val x11Booting: Boolean = false,
    val audioBytesPlayed: Long = 0L,
    val displayRefreshHz: Int = 60,
    val externalMonitors: List<ExternalMonitorInfo> = emptyList(),
    val activeExternalDisplayId: Int? = null,
    val clipboardResyncEpoch: Long = 0L,
) {
    fun withSessionOrientationOverride(mode: DesktopOrientationMode?): DesktopUiState =
        copy(sessionOrientationOverride = mode)

    fun withDesktopFullscreen(enabled: Boolean): DesktopUiState =
        copy(desktopFullscreen = enabled)
}

data class AegisUiState(
    val selectedTab: Int = 0, // 0=Linux, 1=Containers, 2=Workspace, 3=Settings
    val workspaceMode: Int = 0, // 0=Terminal, 1=Desktop
    val daemonConnected: Boolean = false,
    val statusBanner: UiText? = UiText.Res(R.string.msg_daemon_offline),
    val statusEventId: Long = 0L,
    val busy: Boolean = false,
    val busyProgress: Float? = null, // null = indeterminate, 0f..1f = determinate
    val busyLabel: UiText? = null,
    val canCancelBusy: Boolean = false,
    val dnsPort: Int = 0,
    val vpnProxyMode: String = "auto", // "auto", "on", "off"
    val vpnActive: Boolean = false,
    val vpnProxyPort: Int = 0,
    val displayRefreshHz: Int = 60,
    val themeMode: AegisThemeMode = AegisThemeMode.SYSTEM,
    val appLanguageMode: AppLanguageMode = AppLanguageMode.SYSTEM,
    val screenOffFreezeDelaySec: Int = 60,
    val bootAutoStartEnabled: Boolean = false,
    val bootCircuitTripped: Boolean = false,
    // Workstation input, resolution & customizable extra-keys preferences
    val desktopAspectMode: String = DesktopAspectMode.AUTO_FIT.id,
    val desktopDisplayScale: String = DesktopDisplayScale.DEFAULT.id,
    val desktopInputMode: String = DesktopInputMode.TRACKPAD.id,
    val desktopTouchSensitivity: Float = 1.0f,
    val desktopNaturalScroll: Boolean = true,
    val desktopZeroLatencyTap: Boolean = false,
    val desktopThreeFingerTap: String = ThreeFingerTapAction.MIDDLE_CLICK.id,
    val desktopTouchPinchMode: String = DesktopTouchPinchMode.DESKTOP.id,
    val desktopAutoCaptureExternalInput: Boolean = false,
    val desktopCutoutSafeArea: Boolean = false,
    val desktopAutoFullscreen: Boolean = false,
    val desktopCanvasOrientation: String = DesktopCanvasOrientation.LANDSCAPE.id,
    val desktopFullscreenOrientation: String = DesktopOrientationMode.LANDSCAPE.id,
    val desktopKeepScreenOn: Boolean = false,
    val desktopHudStyle: String = DesktopHudStyle.EDGE_TAB.id,
    val desktopHudAnchorEdge: String = DesktopHudPolicy.DEFAULT_ANCHOR_EDGE,
    val desktopHudAnchorYFraction: Float = DesktopHudPolicy.DEFAULT_ANCHOR_Y_FRACTION,
    val desktopHudQuickActions: List<String> = emptyList(),
    val terminalFontSizeSp: Int = 13,
    val terminalExtraKeysJson: String = "",
    val desktopExtraKeysJson: String = "",
    val shareExtraKeysLayout: Boolean = false,
    val probeJson: JSONObject? = null,
    val hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
    val instanceDiskUsage: Map<Int, DiskUsageInfo> = emptyMap(),
    val volumeAllocatedBytes: Map<String, Long> = emptyMap(),
    val commitNeedsBaseExpandIds: Set<Int> = emptySet(),
    val configs: List<InstanceConfig> = emptyList(),
    val localeApplyingInstanceIds: Set<Int> = emptySet(),
    val driverProfiles: List<String> = emptyList(),
    val liveStatuses: Map<Int, LiveInstanceStatus> = emptyMap(),
    val exchangeFilesByInstance: Map<Int, List<ExchangeFileEntry>> = emptyMap(),
    val exchangeFilesLoadingInstanceId: Int? = null,
    val exchangeFilesErrorByInstance: Map<Int, UiText> = emptyMap(),
    val pendingShareBatch: PendingShareBatch? = null,
    // Hardened Native OCI Runner & Opt-In Pods state
    val ociImages: List<OciImageRecord> = emptyList(),
    val ociVolumes: List<OciVolumeConfig> = emptyList(),
    val ociContainers: List<OciContainerConfig> = emptyList(),
    val ociPods: List<OciPodRecord> = emptyList(),
    val livePods: Map<String, LivePodStatus> = emptyMap(),
    val netRelayActive: Boolean = false,
    val hostHasIpv6: Boolean = false,
    val composeDeployInProgress: Boolean = false,
    val ociMirrors: List<String> = emptyList(),
    val ociRegistryCreds: List<RegistryCredSummary> = emptyList(),
    val defaultDistroMirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
    val deviceArch: String = VaultPaths.deviceArch(),
    val ociLogContainerId: Int? = null,
    val ociLogText: String = "",
    // Multi-session PTY terminal state
    val activePtyInstanceId: Int? = null,
    // Diagnostics state
    val selfTestLog: String = "",
) {
    fun withBusy(
        label: UiText,
        progress: Float? = null,
        canCancel: Boolean = false,
    ): AegisUiState = copy(
        busy = true,
        busyProgress = progress,
        busyLabel = label,
        canCancelBusy = canCancel,
        statusBanner = label,
    )

    fun withBanner(
        msg: UiText,
        busy: Boolean = this.busy,
        busyProgress: Float? = if (busy) this.busyProgress else null,
        busyLabel: UiText? = if (busy) this.busyLabel else null,
        canCancelBusy: Boolean = if (busy) this.canCancelBusy else false,
    ): AegisUiState = copy(
        busy = busy,
        busyProgress = busyProgress,
        busyLabel = busyLabel,
        canCancelBusy = canCancelBusy,
        statusBanner = msg,
        statusEventId = statusEventId + 1,
    )

    fun consumeStatusBanner(eventId: Long): AegisUiState =
        if (statusEventId == eventId) copy(statusBanner = null) else this

    fun resolvedTerminalExtraKeys(): ExtraKeyLayoutConfig =
        terminalExtraKeysJson.takeIf { it.isNotBlank() }
            ?.let { parseExtraKeyLayoutJson(it).getOrNull() }
            ?: ExtraKeyDefaults.PRESET_COMPACT_1ROW

    fun resolvedDesktopExtraKeys(): ExtraKeyLayoutConfig {
        val raw = if (shareExtraKeysLayout) terminalExtraKeysJson else desktopExtraKeysJson
        val fallback = if (shareExtraKeysLayout) ExtraKeyDefaults.PRESET_COMPACT_1ROW else ExtraKeyDefaults.PRESET_DESKTOP_2ROW
        return raw.takeIf { it.isNotBlank() }
            ?.let { parseExtraKeyLayoutJson(it).getOrNull() }
            ?: fallback
    }

    fun resolvedDesktopHudQuickActions(): List<DesktopHudActionId> =
        DesktopHudPolicy.resolveQuickActions(desktopHudQuickActions)

    @Suppress("UNUSED_PARAMETER")
    fun toDesktopGestureConfig(smallestWidthDp: Int = 400): DesktopGestureConfig = DesktopGestureConfig(
        mode = DesktopInputMode.fromId(desktopInputMode),
        sensitivity = desktopTouchSensitivity.coerceIn(0.4f, 2.5f),
        naturalScroll = desktopNaturalScroll,
        trackpadZeroLatencyTap = desktopZeroLatencyTap,
        threeFingerTapAction = ThreeFingerTapAction.fromId(desktopThreeFingerTap),
        touchPinchMode = DesktopTouchPinchMode.fromId(desktopTouchPinchMode),
    )
}

/** Detected external USB or Bluetooth keyboard/mouse eligible for exclusive Linux capture. */
data class ExternalInputDeviceInfo(
    val path: String,
    val name: String,
    val bus: String,
    val vendorId: Int,
    val productId: Int,
    val isKeyboard: Boolean,
    val isMouse: Boolean,
    val grabbed: Boolean,
)

/**
 * Isolated UI state for external keyboard & mouse exclusive capture (kept out of [AegisUiState]
 * so hotplug / capture transitions never trigger recomposition of unrelated tabs).
 */
data class ExternalInputUiState(
    val devices: List<ExternalInputDeviceInfo> = emptyList(),
    val userGrabRequested: Boolean = false,
    val captureActive: Boolean = false,
    val grabbedKeyboard: Boolean = false,
    val grabbedMouse: Boolean = false,
    val grabbedCount: Int = 0,
    val releasedByHotkeyEpoch: Long = 0L,
    val firstCaptureHintEpoch: Long = 0L,
) {
    val hasExternalDevices: Boolean get() = devices.isNotEmpty()
    val hasExternalKeyboard: Boolean get() = devices.any { it.isKeyboard }
    val hasExternalMouse: Boolean get() = devices.any { it.isMouse }
}

/** Process inside a Desktop Linux host still holding an open FD to a detaching raw USB device. */
data class UsbActiveHolderUiInfo(
    val pid: Int,
    val comm: String,
)

/** Single allowlisted USB peripheral eligible for exclusive 1:1 Desktop Linux passthrough. */
data class UsbDeviceUiInfo(
    val sysfsId: String,
    val bus: Int,
    val devnum: Int,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val manufacturer: String,
    val kind: String,
    val devNode: String,
    val ttyNodes: List<String> = emptyList(),
    val attachedInstanceId: Int? = null,
    val attachedPaths: List<String> = emptyList(),
) {
    val vidHex: String get() = "%04x".format(vendorId and 0xFFFF)
    val pidHex: String get() = "%04x".format(productId and 0xFFFF)
}

/** Confirmation prompt shown when raw USB detach detects active Linux processes holding the device. */
data class UsbForceDetachPrompt(
    val instanceId: Int,
    val device: UsbDeviceUiInfo,
    val holders: List<UsbActiveHolderUiInfo>,
)

/**
 * Isolated UI state for Milestone 2 (P1a) single-device USB passthrough (kept out of [AegisUiState]
 * so USB hotplug/attach updates never recompose unrelated tabs).
 */
data class UsbPassthroughUiState(
    val generation: Long = 0L,
    val devices: List<UsbDeviceUiInfo> = emptyList(),
    val busySysfsId: String? = null,
    val pendingForceDetach: UsbForceDetachPrompt? = null,
    val lastBanner: UiText? = null,
    val lastBannerEventId: Long = 0L,
) {
    val hasEligibleDevices: Boolean get() = devices.isNotEmpty()
    fun attachedCountFor(instanceId: Int): Int = devices.count { it.attachedInstanceId == instanceId }
}
