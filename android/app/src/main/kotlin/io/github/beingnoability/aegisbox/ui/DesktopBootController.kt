package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopAudioScripts
import io.github.beingnoability.aegisbox.core.DesktopCustomSessionScripts
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DistroMirrorApplier
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
        val bootedKey = bootedDesktopInstances[instId]
        val isBootedMatch = bootedKey == desiredProfile ||
            bootedKey == DesktopCustomSessionScripts.SESSION_XINITRC ||
            bootedKey == DesktopCustomSessionScripts.SESSION_RAW_X11
        val alreadyReady = (live?.xloriePid != null && isBootedMatch) ||
            (sameInstance && cur.desktopConnected && cur.desktopBootPhase == DesktopBootPhase.READY && isBootedMatch)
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

    fun launchRealX11Desktop(
        instId: Int,
        overrideProfileId: String? = null,
        ignoreXinitrc: Boolean = false,
    ) {
        val profileId = DesktopProfiles.normalizeId(
            overrideProfileId ?: vault.listConfigs().firstOrNull { it.id == instId }?.desktopProfile,
        )
        x11BootJob?.cancel()
        x11BootJob = scope.launch(ioDispatcher) {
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

                val hasXinitrc = runCatching {
                    daemon.execCommand(instId, false, listOf("/bin/sh", "-c", DesktopCustomSessionScripts.checkXinitrcScript())).exitCode == 0
                }.getOrDefault(false)

                if (hasXinitrc && !ignoreXinitrc) {
                    launchXinitrcSuspend(instId)
                    return@launch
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
                        DesktopInstallOutcome.UnsupportedPackageManager -> {
                            if (desktopStateProvider().desktopConnected) {
                                launchRawX11Suspend(instId)
                            } else {
                                failDesktopBoot(UiText.Res(R.string.de_err_unsupported_pm))
                            }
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
                val (dpi, cursorSize) = currentDpiAndCursor()
                val res = daemon.execCommand(
                    instId,
                    false,
                    listOf("/bin/sh", "-c", DesktopProfiles.startDesktopSessionScript(profileId, dpi, cursorSize)),
                )
                if (res.exitCode == 0 && res.stdout.contains("X11_DESKTOP_LAUNCHED")) {
                    bootedDesktopInstances[instId] = profileId
                    val audioUnavailable = res.stdout.contains(DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE)
                    updateDesktop {
                        it.copy(
                            x11Booting = false,
                            activeDesktopProfile = profileId,
                            desktopBootPhase = DesktopBootPhase.READY,
                            desktopBootError = null,
                            desktopInstallErrorByInstance = it.desktopInstallErrorByInstance - instId,
                            desktopStatus = if (audioUnavailable) {
                                UiText.Res(R.string.desktop_status_live_no_audio, it.desktopWidth, it.desktopHeight, it.displayRefreshHz, it.gpuTrackLabel)
                            } else {
                                UiText.Res(R.string.desktop_status_live, it.desktopWidth, it.desktopHeight, it.displayRefreshHz, it.gpuTrackLabel)
                            },
                        )
                    }
                    if (hasXinitrc && ignoreXinitrc) {
                        onStatusBanner(UiText.Res(R.string.desktop_xinitrc_override_hint))
                    } else if (audioUnavailable) {
                        onStatusBanner(UiText.Res(R.string.desktop_audio_unavailable_hint))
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

    private fun currentDpiAndCursor(): Pair<Int, Int> {
        val stNow = desktopStateProvider()
        val dpi = stNow.desktopDpi.takeIf { it > 0 }
            ?: DesktopProfiles.recommendedDpiForResolution(stNow.desktopWidth, stNow.desktopHeight)
        val cursorSize = stNow.desktopCursorSize.takeIf { it > 0 } ?: 24
        return dpi to cursorSize
    }

    private fun launchXinitrcSuspend(instId: Int) {
        updateDesktop {
            it.copy(
                desktopBootPhase = DesktopBootPhase.STARTING_DESKTOP,
                desktopStatus = UiText.Res(R.string.desktop_boot_starting),
            )
        }
        val (dpi, cursorSize) = currentDpiAndCursor()
        val res = daemon.execCommand(
            instId,
            false,
            listOf("/bin/sh", "-c", DesktopCustomSessionScripts.startXinitrcSessionScript(dpi, cursorSize)),
        )
        if (res.exitCode == 0 && res.stdout.contains(DesktopCustomSessionScripts.SENTINEL_XINITRC_LAUNCHED)) {
            bootedDesktopInstances[instId] = DesktopCustomSessionScripts.SESSION_XINITRC
            val audioUnavailable = res.stdout.contains(DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE)
            updateDesktop {
                it.copy(
                    x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.READY,
                    desktopBootError = null,
                    desktopStatus = UiText.Res(R.string.desktop_status_live_xinitrc, it.desktopWidth, it.desktopHeight, it.displayRefreshHz),
                )
            }
            if (audioUnavailable) {
                onStatusBanner(UiText.Res(R.string.desktop_audio_unavailable_hint))
            }
            onMaybeAutoFullscreen()
        } else {
            failDesktopBoot(UiMessageMapper.formatDesktopStartFailure(res.exitCode, res.stdout + res.stderr, pageSizeProvider()))
        }
    }

    private fun launchRawX11Suspend(instId: Int) {
        val (dpi, cursorSize) = currentDpiAndCursor()
        val res = daemon.execCommand(
            instId,
            false,
            listOf("/bin/sh", "-c", DesktopCustomSessionScripts.startRawX11SessionScript(dpi, cursorSize)),
        )
        if (res.exitCode == 0 && res.stdout.contains(DesktopCustomSessionScripts.SENTINEL_RAW_LAUNCHED)) {
            bootedDesktopInstances[instId] = DesktopCustomSessionScripts.SESSION_RAW_X11
            updateDesktop {
                it.copy(
                    x11Booting = false,
                    desktopBootPhase = DesktopBootPhase.READY,
                    desktopBootError = null,
                    desktopStatus = UiText.Res(R.string.desktop_status_live_raw_x11, it.desktopWidth, it.desktopHeight, it.displayRefreshHz),
                )
            }
            onStatusBanner(UiText.Res(R.string.desktop_raw_x11_hint))
            onMaybeAutoFullscreen()
        } else {
            failDesktopBoot(UiMessageMapper.formatDesktopStartFailure(res.exitCode, res.stdout + res.stderr, pageSizeProvider()))
        }
    }

    /** Dismiss pre-warm failure and enter Raw X11 (`:0`) canvas directly while `Xlorie` is live. */
    fun openRawX11Display(instId: Int) {
        x11BootJob?.cancel()
        x11BootJob = scope.launch(ioDispatcher) {
            updateDesktop {
                it.copy(
                    desktopInstanceId = instId,
                    x11Booting = true,
                    desktopBootPhase = DesktopBootPhase.STARTING_DESKTOP,
                    desktopBootError = null,
                    desktopStatus = UiText.Res(R.string.desktop_boot_starting),
                )
            }
            try {
                launchRawX11Suspend(instId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failDesktopBoot(UiText.Res(R.string.desktop_status_x11_error, e.message.orEmpty()))
            }
        }
    }

    fun probeDesktopEnvironments(instId: Int) {
        scope.launch(ioDispatcher) { installController.probeGuestDesktopEnvSync(instId) }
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
        sheetInstallJob = scope.launch(ioDispatcher) {
            val liveState = liveStatusesProvider()[cfg.id]?.state
            if (liveState == "Frozen") {
                try {
                    daemon.thawInstance(cfg.id)
                    runCatching {
                        val fresh = vault.listConfigs().firstOrNull { it.id == cfg.id } ?: cfg
                        if (DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, fresh)) {
                            onConfigsMutated()
                        }
                    }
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
                    DesktopInstallOutcome.UnsupportedPackageManager -> {
                        val err = UiText.Res(R.string.de_err_unsupported_pm)
                        updateDesktop { cur -> cur.copy(desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (cfg.id to err)) }
                        onStatusBanner(err)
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
                onOpenWorkspaceDesktop()
                launchRealX11Desktop(cfg.id, pid, ignoreXinitrc = true)
            } else if (liveStatusesProvider()[cfg.id]?.xloriePid != null) {
                if (xlorieRestarted) {
                    onReconnectPresenter()
                    delay(300L)
                }
                launchRealX11Desktop(cfg.id, pid, ignoreXinitrc = true)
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
        launchRealX11Desktop(instId, DesktopProfiles.ID_OPENBOX, ignoreXinitrc = true)
    }

    fun launch3dGpuDemo(instId: Int) = scope.launch(ioDispatcher) {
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
