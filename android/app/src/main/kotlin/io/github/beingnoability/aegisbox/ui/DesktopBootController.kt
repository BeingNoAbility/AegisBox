package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns 4-stage X11 desktop boot pre-warm (`launchRealX11Desktop`), profile installation &
 * switching (`installOrSwitchDesktopProfile`), Openbox fallback, and 3D GPU smoke test for
 * [DesktopSessionController].
 */
internal class DesktopBootController(
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val installController: DesktopInstallController,
    private val desktopStateProvider: () -> DesktopUiState,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val updateDesktop: ((DesktopUiState) -> DesktopUiState) -> Unit,
    private val onConfigsMutated: () -> Unit,
    private val onRefreshTelemetry: () -> Unit,
    private val onStatusBanner: (UiText) -> Unit,
    private val onOpenWorkspaceDesktop: () -> Unit,
    private val onReconnectPresenter: () -> Unit,
    private val onMaybeAutoFullscreen: () -> Unit,
    private val onResetAutoFullscreen: () -> Unit,
    private val pageSizeProvider: () -> Long,
) {
    private val bootedDesktopInstances = ConcurrentHashMap<Int, String>()

    @Volatile
    private var x11BootJob: Job? = null

    @Volatile
    private var sheetInstallJob: Job? = null

    fun cancelBootJob() {
        x11BootJob?.cancel()
        x11BootJob = null
    }

    fun clearBootedInstance(instId: Int) {
        bootedDesktopInstances.remove(instId)
    }

    fun clearAllBootedInstances() {
        bootedDesktopInstances.clear()
    }

    fun openDesktopTab(instId: Int) {
        onOpenWorkspaceDesktop()
        val live = liveStatusesProvider()[instId]
        val cur = desktopStateProvider()
        val desiredProfile = DesktopProfiles.normalizeId(
            vault.listConfigs().firstOrNull { it.id == instId }?.desktopProfile,
        )
        val sameInstance = cur.desktopInstanceId == instId
        val alreadyBooting = sameInstance && cur.x11Booting && cur.activeDesktopProfile == desiredProfile
        val alreadyReady = (live?.xloriePid != null && bootedDesktopInstances[instId] == desiredProfile) ||
            (sameInstance && cur.desktopConnected && cur.desktopBootPhase == DesktopBootPhase.READY && cur.activeDesktopProfile == desiredProfile)
        if (!sameInstance) onResetAutoFullscreen()
        updateDesktop {
            it.copy(
                desktopInstanceId = instId,
                activeDesktopProfile = desiredProfile,
                desktopBootPhase = when {
                    alreadyBooting -> it.desktopBootPhase
                    alreadyReady -> DesktopBootPhase.READY
                    else -> DesktopBootPhase.CONNECTING_DISPLAY
                },
                desktopBootError = if (alreadyBooting) it.desktopBootError else null,
                desktopStatus = if (alreadyReady || alreadyBooting) it.desktopStatus
                else UiText.Res(R.string.desktop_boot_connecting_display),
            )
        }
        if (alreadyReady) {
            onMaybeAutoFullscreen()
        } else if (!alreadyBooting && daemon.isConnected) {
            launchRealX11Desktop(instId, desiredProfile)
        }
    }

    private fun failDesktopBoot(err: UiText) = updateDesktop {
        it.copy(x11Booting = false, desktopBootPhase = DesktopBootPhase.FAILED, desktopBootError = err, desktopStatus = err)
    }

    fun launchRealX11Desktop(instId: Int, overrideProfileId: String? = null) {
        val profileId = DesktopProfiles.normalizeId(
            overrideProfileId ?: vault.listConfigs().firstOrNull { it.id == instId }?.desktopProfile,
        )
        x11BootJob?.cancel()
        x11BootJob = scope.launch(Dispatchers.IO) {
            updateDesktop {
                it.copy(
                    desktopInstanceId = instId,
                    activeDesktopProfile = profileId,
                    x11Booting = true,
                    desktopBootPhase = DesktopBootPhase.CONNECTING_DISPLAY,
                    desktopBootError = null,
                    desktopInstallErrorByInstance = it.desktopInstallErrorByInstance - instId,
                    desktopStatus = UiText.Res(R.string.desktop_boot_connecting_display),
                )
            }
            try {
                var waitedMs = 0L
                while (!desktopStateProvider().desktopConnected && waitedMs < 2500L) {
                    delay(100L)
                    waitedMs += 100L
                }

                updateDesktop {
                    it.copy(
                        desktopBootPhase = DesktopBootPhase.CHECKING_ENV,
                        desktopStatus = UiText.Res(R.string.desktop_boot_checking_env),
                    )
                }
                val check = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", DesktopProfiles.checkProfileInstalledScript(profileId)))

                var xlorieRestarted = false
                if (check.exitCode != 0) {
                    updateDesktop {
                        it.copy(
                            desktopBootPhase = DesktopBootPhase.INSTALLING_DESKTOP,
                            desktopInstallProgress = 0f,
                            desktopInstallPkgCount = 0,
                            desktopInstallStage = DesktopInstallStage.PREPARING,
                            desktopInstallDetail = "",
                            desktopStatus = UiText.Res(R.string.desktop_boot_installing),
                        )
                    }
                    when (val outcome = installController.installProfileSuspend(instId, profileId)) {
                        is DesktopInstallOutcome.Installed -> xlorieRestarted = outcome.xlorieRestarted
                        DesktopInstallOutcome.Cancelled -> {
                            updateDesktop {
                                it.copy(
                                    x11Booting = false,
                                    desktopBootPhase = DesktopBootPhase.IDLE,
                                    desktopBootError = null,
                                    desktopStatus = UiText.Res(R.string.de_install_cancelled),
                                )
                            }
                            return@launch
                        }
                        DesktopInstallOutcome.Busy -> {
                            failDesktopBoot(UiText.Res(R.string.de_install_busy))
                            return@launch
                        }
                        is DesktopInstallOutcome.Failed -> {
                            failDesktopBoot(outcome.reason)
                            return@launch
                        }
                    }
                } else {
                    xlorieRestarted = runCatching { daemon.refreshXlorieXkb(instId) }.getOrDefault(false)
                }

                if (xlorieRestarted) {
                    onReconnectPresenter()
                    delay(300L)
                }

                updateDesktop {
                    it.copy(
                        desktopBootPhase = DesktopBootPhase.STARTING_DESKTOP,
                        desktopStatus = UiText.Res(R.string.desktop_boot_starting),
                    )
                }
                val stNow = desktopStateProvider()
                val dpi = stNow.desktopDpi.takeIf { it > 0 }
                    ?: DesktopProfiles.recommendedDpiForResolution(stNow.desktopWidth, stNow.desktopHeight)
                val cursorSize = stNow.desktopCursorSize.takeIf { it > 0 } ?: 24
                val res = daemon.execCommand(
                    instId,
                    false,
                    listOf("/bin/sh", "-c", DesktopProfiles.startDesktopSessionScript(profileId, dpi, cursorSize)),
                )
                if (res.exitCode == 0 && res.stdout.contains("X11_DESKTOP_LAUNCHED")) {
                    bootedDesktopInstances[instId] = profileId
                    updateDesktop {
                        it.copy(
                            x11Booting = false,
                            activeDesktopProfile = profileId,
                            desktopBootPhase = DesktopBootPhase.READY,
                            desktopBootError = null,
                            desktopInstallErrorByInstance = it.desktopInstallErrorByInstance - instId,
                            desktopStatus = UiText.Res(R.string.desktop_status_live, it.desktopWidth, it.desktopHeight, it.displayRefreshHz, it.gpuTrackLabel),
                        )
                    }
                    onMaybeAutoFullscreen()
                } else {
                    failDesktopBoot(UiMessageMapper.formatDesktopStartFailure(res.exitCode, res.stdout + res.stderr, pageSizeProvider()))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failDesktopBoot(UiText.Res(R.string.desktop_status_x11_error, e.message.orEmpty()))
            }
        }
    }

    fun probeDesktopEnvironments(instId: Int) {
        scope.launch(Dispatchers.IO) { installController.probeGuestDesktopEnvSync(instId) }
    }

    fun setDefaultDesktopProfileOnly(cfg: InstanceConfig, profileId: String) {
        val pid = DesktopProfiles.normalizeId(profileId)
        vault.updateInstanceDesktopProfile(cfg.id, pid)
        onConfigsMutated()
        onStatusBanner(UiText.Res(R.string.de_msg_default_saved, cfg.name, UiMessageMapper.desktopProfileName(pid)))
    }

    fun installOrSwitchDesktopProfile(
        cfg: InstanceConfig,
        profileId: String,
        openDesktopAfter: Boolean,
        startInstanceSync: suspend (InstanceConfig) -> Boolean,
        onDesktopOpened: () -> Unit = {},
    ) {
        val pid = DesktopProfiles.normalizeId(profileId)
        if (!daemon.isConnected) {
            onStatusBanner(UiText.Res(R.string.msg_connect_first))
            return
        }
        if (installController.isInstalling(cfg.id)) {
            onStatusBanner(UiText.Res(R.string.de_install_busy))
            return
        }
        sheetInstallJob = scope.launch(Dispatchers.IO) {
            val liveState = liveStatusesProvider()[cfg.id]?.state
            if (liveState == "Frozen") {
                try {
                    daemon.thawInstance(cfg.id)
                    onRefreshTelemetry()
                } catch (e: Exception) {
                    val raw = e.message.orEmpty()
                    val msg = if (raw.contains("STORAGE_GUARD_LOW_SPACE") || raw.contains("low space guard")) {
                        UiText.Res(R.string.msg_storage_guard_resume_blocked)
                    } else {
                        UiText.Res(R.string.msg_instance_freeze_failed, raw)
                    }
                    onStatusBanner(msg)
                    return@launch
                }
            } else if (liveState == null || liveState == "Stopped") {
                if (!startInstanceSync(cfg)) return@launch
            }
            val check = runCatching {
                daemon.execCommand(cfg.id, false, listOf("/bin/sh", "-c", DesktopProfiles.checkProfileInstalledScript(pid)))
            }.getOrNull()
            var xlorieRestarted = false
            if (check == null || check.exitCode != 0) {
                when (val outcome = installController.installProfileSuspend(cfg.id, pid)) {
                    is DesktopInstallOutcome.Installed -> {
                        xlorieRestarted = outcome.xlorieRestarted
                        onStatusBanner(UiText.Res(R.string.de_msg_installed, UiMessageMapper.desktopProfileName(pid), cfg.name))
                    }
                    DesktopInstallOutcome.Cancelled -> {
                        onStatusBanner(UiText.Res(R.string.de_install_cancelled))
                        return@launch
                    }
                    DesktopInstallOutcome.Busy -> {
                        onStatusBanner(UiText.Res(R.string.de_install_busy))
                        return@launch
                    }
                    is DesktopInstallOutcome.Failed -> {
                        onStatusBanner(outcome.reason)
                        return@launch
                    }
                }
            } else {
                vault.updateInstanceDesktopProfile(cfg.id, pid)
                onConfigsMutated()
                onStatusBanner(UiText.Res(R.string.de_msg_switched, cfg.name, UiMessageMapper.desktopProfileName(pid)))
            }
            bootedDesktopInstances.remove(cfg.id)
            if (openDesktopAfter) {
                withContext(Dispatchers.Main) { onDesktopOpened() }
                openDesktopTab(cfg.id)
            } else if (liveStatusesProvider()[cfg.id]?.xloriePid != null) {
                if (xlorieRestarted) {
                    onReconnectPresenter()
                    delay(300L)
                }
                launchRealX11Desktop(cfg.id, pid)
            }
        }
    }

    fun cancelDesktopInstall(instId: Int) {
        installController.cancelInstall(instId)
        val st = desktopStateProvider()
        if (st.desktopInstanceId == instId && st.desktopBootPhase == DesktopBootPhase.INSTALLING_DESKTOP) {
            x11BootJob?.cancel()
            updateDesktop {
                it.copy(
                    x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.IDLE,
                    desktopBootError = null,
                    desktopStatus = UiText.Res(R.string.de_install_cancelled),
                )
            }
        }
    }

    fun fallbackDesktopToOpenbox(instId: Int) {
        vault.updateInstanceDesktopProfile(instId, DesktopProfiles.ID_OPENBOX)
        onConfigsMutated()
        bootedDesktopInstances.remove(instId)
        launchRealX11Desktop(instId, DesktopProfiles.ID_OPENBOX)
    }

    fun launch3dGpuDemo(instId: Int) = scope.launch(Dispatchers.IO) {
        updateDesktop { it.copy(x11Booting = true, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_boot)) }
        try {
            val ins = daemon.execCommand(instId, true, listOf("/bin/sh", "-c", GuestScripts.install3dGpuDemoScript()))
            if (ins.exitCode != 0) {
                val err = UiMessageMapper.formatGpuDemoInstallFailure(ins.exitCode, ins.stderr + ins.stdout, pageSizeProvider())
                updateDesktop { it.copy(x11Booting = false, desktopStatus = err) }
                return@launch
            }
            val res = daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.run3dGpuDemoScript()))
            val glLine = res.stdout.lines().firstOrNull { it.startsWith("GLINFO=") }?.removePrefix("GLINFO=")?.trim()?.take(140)
                ?: (res.stdout + res.stderr).take(120)
            updateDesktop { it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_result, glLine)) }
        } catch (e: Exception) {
            updateDesktop { it.copy(x11Booting = false, desktopStatus = UiText.Res(R.string.desktop_status_gpu_demo_error, e.message.orEmpty())) }
        }
    }
}
