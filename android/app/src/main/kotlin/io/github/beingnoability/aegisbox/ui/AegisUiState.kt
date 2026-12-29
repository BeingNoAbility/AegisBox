package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskUsageInfo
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
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.ui.theme.AegisThemeMode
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
    val desktopConnected: Boolean = false,
    val desktopFullscreen: Boolean = false,
    val manualLandscapeLocked: Boolean = false,
    val orientationRestorePending: Boolean = false,
    val orientationRestoreNeedsPortrait: Boolean = false,
    val orientationRestoreToken: Long = 0L,
    val showFpsOverlay: Boolean = false,
    val resolutionPreset: String = "auto", // "auto", "720p", "900p", "1080p"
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
    val touchpadMode: Boolean = false,
    val pointerX: Int = 640,
    val pointerY: Int = 360,
    val x11Booting: Boolean = false,
    val audioBytesPlayed: Long = 0L,
    val displayRefreshHz: Int = 60,
    val externalMonitors: List<ExternalMonitorInfo> = emptyList(),
    val activeExternalDisplayId: Int? = null,
) {
    fun withManualLandscapeLocked(locked: Boolean): DesktopUiState = copy(
        manualLandscapeLocked = locked,
        orientationRestorePending = false,
        orientationRestoreNeedsPortrait = false,
    )

    fun withOrientationRestoreConsumed(token: Long): DesktopUiState =
        if (orientationRestoreToken == token) {
            copy(orientationRestorePending = false, orientationRestoreNeedsPortrait = false)
        } else {
            this
        }

    fun withOrientationRestoreRequested(): DesktopUiState =
        if (orientationRestorePending && orientationRestoreNeedsPortrait && !manualLandscapeLocked) {
            this
        } else {
            copy(
                manualLandscapeLocked = false,
                orientationRestorePending = true,
                orientationRestoreNeedsPortrait = manualLandscapeLocked,
                orientationRestoreToken = orientationRestoreToken + 1L,
            )
        }

    fun withDesktopFullscreen(enabled: Boolean): DesktopUiState =
        if (desktopFullscreen && !enabled) {
            copy(
                desktopFullscreen = false,
                manualLandscapeLocked = false,
                orientationRestorePending = true,
                orientationRestoreNeedsPortrait = manualLandscapeLocked,
                orientationRestoreToken = orientationRestoreToken + 1L,
            )
        } else {
            copy(desktopFullscreen = enabled)
        }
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
    val probeJson: JSONObject? = null,
    val hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
    val instanceDiskUsage: Map<Int, DiskUsageInfo> = emptyMap(),
    val volumeAllocatedBytes: Map<String, Long> = emptyMap(),
    val commitNeedsBaseExpandIds: Set<Int> = emptySet(),
    val configs: List<InstanceConfig> = emptyList(),
    val driverProfiles: List<String> = emptyList(),
    val liveStatuses: Map<Int, LiveInstanceStatus> = emptyMap(),
    val exchangeFilesByInstance: Map<Int, List<ExchangeFileEntry>> = emptyMap(),
    val exchangeFilesLoadingInstanceId: Int? = null,
    val exchangeFilesErrorByInstance: Map<Int, UiText> = emptyMap(),
    // Hardened Native OCI Runner & Opt-In Pods state
    val ociImages: List<OciImageRecord> = emptyList(),
    val ociVolumes: List<OciVolumeConfig> = emptyList(),
    val ociContainers: List<OciContainerConfig> = emptyList(),
    val ociPods: List<OciPodRecord> = emptyList(),
    val livePods: Map<String, LivePodStatus> = emptyMap(),
    val netRelayActive: Boolean = false,
    val composeDeployInProgress: Boolean = false,
    val ociMirrors: List<String> = emptyList(),
    val ociRegistryCreds: List<RegistryCredSummary> = emptyList(),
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
}
