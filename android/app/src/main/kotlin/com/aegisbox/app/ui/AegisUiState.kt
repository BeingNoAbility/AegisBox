package com.aegisbox.app.ui

import com.aegisbox.app.core.ExternalMonitorInfo
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.LivePodStatus
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPodRecord
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.core.RegistryCredSummary
import org.json.JSONObject

/**
 * Isolated high-frequency desktop/presenter telemetry state so 60/120Hz FPS & pointer
 * updates never force unrelated tabs/cards to recompose.
 */
data class DesktopUiState(
    val desktopInstanceId: Int? = null,
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val desktopConnected: Boolean = false,
    val gpuTrackLabel: String = "Standby",
    val gpuName: String = "Not attached",
    val desktopFps: Int = 0,
    val desktopTotalFrames: Int = 0,
    val desktopStatus: String = "Start an instance and tap Desktop to attach zero-copy AHardwareBuffer presenter.",
    val touchpadMode: Boolean = false,
    val pointerX: Int = 640,
    val pointerY: Int = 360,
    val x11Booting: Boolean = false,
    val audioBytesPlayed: Long = 0L,
    val displayRefreshHz: Int = 60,
    val externalMonitors: List<ExternalMonitorInfo> = emptyList(),
    val activeExternalDisplayId: Int? = null,
)

data class AegisUiState(
    val selectedTab: Int = 0, // 0=Instances, 1=Desktop, 2=Terminal, 3=OCI, 4=Diagnostics
    val daemonConnected: Boolean = false,
    val statusBanner: String = "Tap Connect to launch aegisd via KernelSU su",
    val busy: Boolean = false,
    val dnsPort: Int = 0,
    val vpnProxyMode: String = "auto", // "auto" (inject when VPN active), "on" (always inject), "off"
    val vpnActive: Boolean = false,
    val vpnProxyPort: Int = 0,
    val displayRefreshHz: Int = 60,
    val screenOffFreezeDelaySec: Int = 60,
    val bootAutoStartEnabled: Boolean = false,
    val bootCircuitTripped: Boolean = false,
    val probeJson: JSONObject? = null,
    val configs: List<InstanceConfig> = emptyList(),
    val driverProfiles: List<String> = emptyList(),
    val liveStatuses: Map<Int, LiveInstanceStatus> = emptyMap(),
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
    // Desktop / Presenter state (mirrored from DesktopUiState for Phase 1 AegisScreens compatibility)
    val desktopInstanceId: Int? = null,
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val desktopConnected: Boolean = false,
    val gpuTrackLabel: String = "Standby",
    val gpuName: String = "Not attached",
    val desktopFps: Int = 0,
    val desktopTotalFrames: Int = 0,
    val desktopStatus: String = "Start an instance and tap Desktop to attach zero-copy AHardwareBuffer presenter.",
    val touchpadMode: Boolean = false,
    val pointerX: Int = 640,
    val pointerY: Int = 360,
    val x11Booting: Boolean = false,
    val audioBytesPlayed: Long = 0L,
    val externalMonitors: List<ExternalMonitorInfo> = emptyList(),
    val activeExternalDisplayId: Int? = null,
    // Terminal state
    val activePtyInstanceId: Int? = null,
    val terminalLog: String = "AegisBox PTY Terminal — start an instance and press Terminal to attach.\n",
    // Diagnostics state
    val selfTestLog: String = "",
)
