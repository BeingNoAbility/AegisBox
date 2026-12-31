package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopInstallProgress
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.DistroMirrorApplier
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.GuestDesktopProbe
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

sealed interface DesktopInstallOutcome {
    data class Installed(val xlorieRestarted: Boolean) : DesktopInstallOutcome
    data object Cancelled : DesktopInstallOutcome
    data object Busy : DesktopInstallOutcome
    data object UnsupportedPackageManager : DesktopInstallOutcome
    data class Failed(val reason: UiText) : DesktopInstallOutcome
}

/**
 * Owns instance-scoped single-flight Desktop Environment probing, dual-side space preflight,
 * streaming `ExecStream` installation with clean cancellation (`SIGTERM` 4s -> `SIGKILL`),
 * screen-off freeze exemption (`activeMaintenanceIds`), post-install `FITRIM`, and XKB refresh.
 */
class DesktopInstallController(
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val activeMaintenanceIds: MutableSet<Int>,
    private val hostStorageProvider: () -> HostStorageSnapshot,
    private val updateDesktop: ((DesktopUiState) -> DesktopUiState) -> Unit,
    private val onConfigsMutated: () -> Unit,
    private val onRefreshTelemetry: () -> Unit,
    private val pageSizeProvider: () -> Long = { 4096L },
) {
    companion object {
        private const val MAX_LOG_LINES = 80
        private val ANSI_CSI_RE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    }

    private val inFlightInstalls = ConcurrentHashMap.newKeySet<Int>()
    private val activeHandles = ConcurrentHashMap<Int, ExecStreamHandle>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<Int>()

    fun isInstalling(instId: Int): Boolean = instId in inFlightInstalls

    /** Probe installed desktop profiles, guest `/` free MiB, and package manager on a RUNNING instance. */
    fun probeGuestDesktopEnvSync(instId: Int): GuestDesktopProbe? {
        if (!daemon.isConnected) return null
        updateDesktop { it.copy(probingDesktopInstanceId = instId) }
        return try {
            val res = daemon.execCommand(
                id = instId,
                laneB = false,
                argv = listOf("/bin/sh", "-c", DesktopProfiles.probeGuestDesktopEnvScript()),
            )
            if (res.exitCode != 0 || !res.stdout.contains("PM=")) {
                updateDesktop { cur ->
                    cur.copy(probingDesktopInstanceId = if (cur.probingDesktopInstanceId == instId) null else cur.probingDesktopInstanceId)
                }
                return null
            }
            val probe = DesktopProfiles.parseGuestProbeOutput(res.stdout)
            updateDesktop { cur ->
                cur.copy(
                    probingDesktopInstanceId = if (cur.probingDesktopInstanceId == instId) null else cur.probingDesktopInstanceId,
                    installedDesktopProfilesByInstance = cur.installedDesktopProfilesByInstance + (instId to probe.installedProfiles),
                    guestFreeMbByInstance = cur.guestFreeMbByInstance + (instId to probe.freeMb),
                    guestPackageManagerByInstance = cur.guestPackageManagerByInstance + (instId to probe.packageManager),
                )
            }
            probe
        } catch (_: Exception) {
            updateDesktop { cur ->
                cur.copy(probingDesktopInstanceId = if (cur.probingDesktopInstanceId == instId) null else cur.probingDesktopInstanceId)
            }
            null
        }
    }

    fun clearInstanceError(instId: Int) {
        updateDesktop { cur ->
            cur.copy(desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance - instId)
        }
    }

    fun clearInstanceCache(instId: Int) {
        updateDesktop { cur ->
            cur.copy(
                installedDesktopProfilesByInstance = cur.installedDesktopProfilesByInstance - instId,
                guestFreeMbByInstance = cur.guestFreeMbByInstance - instId,
                guestPackageManagerByInstance = cur.guestPackageManagerByInstance - instId,
                desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance - instId,
                desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance - instId,
            )
        }
    }

    /**
     * Cancel an active streaming desktop installation for [instId].
     * Closes the reverse-connect Unix socket immediately so `aegisd` terminates the guest process
     * group cleanly (`SIGTERM` 4s grace -> `SIGKILL`), never interrupting `ctrl.sock`.
     */
    fun cancelInstall(instId: Int): Boolean {
        val wasActive = instId in inFlightInstalls || activeHandles.containsKey(instId)
        if (!wasActive) return false
        cancelledIds.add(instId)
        activeHandles.remove(instId)?.cancel()
        updateDesktop { cur ->
            if (cur.desktopInstallInstanceId == instId) {
                cur.copy(
                    desktopInstallInstanceId = null,
                    desktopInstallProfileId = null,
                    desktopInstallStage = null,
                    desktopInstallProgress = 0f,
                    desktopInstallPkgCount = 0,
                    desktopInstallDetail = "",
                    desktopInstallCancellable = false,
                    desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance - instId,
                )
            } else {
                cur
            }
        }
        return true
    }

    /** Cancel all active desktop installs (invoked on Stop All / ViewModel cleanup). */
    fun cancelAllInstalls() {
        val ids = (inFlightInstalls + activeHandles.keys).toSet()
        for (id in ids) {
            cancelInstall(id)
        }
        updateDesktop { cur ->
            cur.copy(
                installedDesktopProfilesByInstance = emptyMap(),
                guestFreeMbByInstance = emptyMap(),
                guestPackageManagerByInstance = emptyMap(),
                desktopInstallErrorByInstance = emptyMap(),
                desktopInstallLogsByInstance = emptyMap(),
            )
        }
    }

    /**
     * Execute atomic single-flight dual-side space preflight + streaming `ExecStream` installation
     * of [profileId] on running instance [instId]. Persists [profileId] as default and runs
     * `FITRIM` + `RefreshXlorieXkb` automatically on success.
     */
    suspend fun installProfileSuspend(instId: Int, profileId: String): DesktopInstallOutcome {
        val pid = DesktopProfiles.normalizeId(profileId)
        val spec = DesktopProfiles.specFor(pid)
        if (!daemon.isConnected) {
            return DesktopInstallOutcome.Failed(UiText.Res(R.string.msg_connect_first))
        }
        // Atomic single-flight claim BEFORE preflight/openExecStream so a losing concurrent caller
        // can NEVER clear the winner's maintenance lock or UI state in finally!
        if (!inFlightInstalls.add(instId)) {
            return DesktopInstallOutcome.Busy
        }
        val claimedMaintenance = activeMaintenanceIds.add(instId)
        if (!claimedMaintenance) {
            inFlightInstalls.remove(instId)
            return DesktopInstallOutcome.Busy
        }

        cancelledIds.remove(instId)
        val logRing = ArrayDeque<String>(MAX_LOG_LINES + 1)
        val progressRef = AtomicReference(DesktopInstallProgress(DesktopInstallStage.PREPARING, 0.06f, ""))
        var lastUiEmitMs = 0L
        var handle: ExecStreamHandle? = null

        updateDesktop { cur ->
            cur.copy(
                desktopInstallProgress = 0f,
                desktopInstallPkgCount = 0,
                desktopInstallStage = DesktopInstallStage.PREPARING,
                desktopInstallDetail = "",
            )
        }

        return try {
            // Dual-side preflight space, inode & package-manager check before starting download
            val hostStorage = hostStorageProvider()
            if (hostStorage.totalBytes > 0L) {
                val hostHeadroomMb = ((hostStorage.availBytes - hostStorage.reserveBytes).coerceAtLeast(0L)) / DiskStorageStats.MIB
                if (hostHeadroomMb < spec.minHostHeadroomMb.toLong()) {
                    val err = UiText.Res(R.string.de_err_host_space, hostHeadroomMb, spec.minHostHeadroomMb)
                    updateDesktop { cur -> cur.copy(desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (instId to err)) }
                    return DesktopInstallOutcome.Failed(err)
                }
            }
            val probe = probeGuestDesktopEnvSync(instId)
            if (probe != null) {
                if (probe.packageManager == "unknown") {
                    return DesktopInstallOutcome.UnsupportedPackageManager
                }
                if (probe.freeMb > 0L && probe.freeMb < spec.minGuestFreeMb.toLong()) {
                    val err = UiText.Res(R.string.de_err_guest_space, probe.freeMb, spec.minGuestFreeMb)
                    updateDesktop { cur -> cur.copy(desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (instId to err)) }
                    return DesktopInstallOutcome.Failed(err)
                }
                if (probe.freeInodes > 0L && probe.freeInodes < spec.minGuestFreeInodes) {
                    val err = UiText.Res(R.string.desktop_error_insufficient_inodes, probe.freeInodes, spec.minGuestFreeInodes)
                    updateDesktop { cur -> cur.copy(desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (instId to err)) }
                    return DesktopInstallOutcome.Failed(err)
                }
            }
            if (cancelledIds.remove(instId)) {
                return DesktopInstallOutcome.Cancelled
            }

            // Ensure configured first-party package mirror is synced before downloading desktop packages
            val instanceCfg = runCatching {
                vault.listConfigs().firstOrNull { it.id == instId }
            }.getOrNull()
            runCatching {
                instanceCfg?.let { cfg ->
                    DistroMirrorApplier.syncInstanceMirrorIfNeeded(daemon, vault, cfg)
                }
            }
            val guestLocale = DistroLocaleScripts.normalizeLocale(instanceCfg?.guestLocale)

            updateDesktop { cur ->
                cur.copy(
                    desktopInstallInstanceId = instId,
                    desktopInstallProfileId = pid,
                    desktopInstallStage = DesktopInstallStage.PREPARING,
                    desktopInstallProgress = 0.06f,
                    desktopInstallPkgCount = 0,
                    desktopInstallDetail = "",
                    desktopInstallLogs = emptyList(),
                    desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance - instId,
                    desktopInstallCancellable = true,
                    desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance - instId,
                )
            }

            handle = daemon.openExecStream(
                id = instId,
                laneB = true,
                argv = listOf("/bin/sh", "-c", DesktopProfiles.installProfileScript(pid, guestLocale)),
                cwd = "/",
                exclusive = true,
                onLine = { rawLine, _ ->
                    val cleaned = ANSI_CSI_RE.replace(rawLine, "").trim()
                    if (cleaned.isEmpty()) return@openExecStream
                    val next = DesktopProfiles.parseProgressLine(cleaned, progressRef.get())
                    progressRef.set(next)
                    val snapshotLogs = synchronized(logRing) {
                        if (!cleaned.startsWith("AEGIS_STAGE:") && !cleaned.startsWith("AEGIS_DESKTOP_INSTALL_OK:")) {
                            if (logRing.size >= MAX_LOG_LINES) logRing.removeFirst()
                            logRing.addLast(cleaned)
                        }
                        logRing.toList()
                    }
                    val now = System.currentTimeMillis()
                    if (cleaned.startsWith("AEGIS_STAGE:") || now - lastUiEmitMs >= 120L) {
                        lastUiEmitMs = now
                        updateDesktop { cur ->
                            if (cur.desktopInstallInstanceId == instId) {
                                cur.copy(
                                    desktopInstallStage = next.stage,
                                    desktopInstallProgress = next.progress,
                                    desktopInstallPkgCount = next.pkgCount,
                                    desktopInstallDetail = next.detailLine,
                                    desktopInstallLogs = snapshotLogs,
                                    desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance + (instId to snapshotLogs),
                                )
                            } else {
                                cur
                            }
                        }
                    }
                },
            )
            activeHandles[instId] = handle
            // Close the race window if user tapped Cancel while openExecStream() was connecting!
            if (cancelledIds.remove(instId)) {
                runCatching { handle.cancel() }
                return DesktopInstallOutcome.Cancelled
            }

            val exitCode = runInterruptible(Dispatchers.IO) { handle.awaitExit(1_200_000L) }
            if (cancelledIds.remove(instId)) {
                return DesktopInstallOutcome.Cancelled
            }
            if (exitCode != 0) {
                val tail = synchronized(logRing) { logRing.lastOrNull().orEmpty() }.take(140)
                val err = UiMessageMapper.formatDesktopInstallFailure(exitCode, tail, pageSizeProvider())
                val finalLogs = synchronized(logRing) { logRing.toList() }
                updateDesktop { cur ->
                    cur.copy(
                        desktopInstallLogs = finalLogs,
                        desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance + (instId to finalLogs),
                        desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (instId to err),
                    )
                }
                return DesktopInstallOutcome.Failed(err)
            }

            // Post-install maintenance: reclaim sparse package-cache holes, refresh Xlorie XKB, persist profile
            updateDesktop { cur ->
                cur.copy(
                    desktopInstallStage = DesktopInstallStage.CONFIGURING,
                    desktopInstallProgress = 0.96f,
                )
            }
            runCatching { daemon.trimInstance(instId) }
            if (guestLocale != DistroLocaleScripts.LOCALE_EN) {
                runCatching { daemon.updateInstanceLocale(instId, guestLocale) }
            }
            val xlorieRestarted = runCatching { daemon.refreshXlorieXkb(instId) }.getOrDefault(false)
            vault.updateInstanceDesktopProfile(instId, pid)
            onConfigsMutated()
            probeGuestDesktopEnvSync(instId)
            onRefreshTelemetry()

            val finalLogs = synchronized(logRing) { logRing.toList() }
            updateDesktop { cur ->
                cur.copy(
                    activeDesktopProfile = pid,
                    desktopInstallProgress = 1.0f,
                    desktopInstallLogs = finalLogs,
                    desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance + (instId to finalLogs),
                    desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance - instId,
                )
            }
            DesktopInstallOutcome.Installed(xlorieRestarted = xlorieRestarted)
        } catch (e: CancellationException) {
            cancelledIds.add(instId)
            runCatching { handle?.cancel() }
            throw e
        } catch (e: Exception) {
            if (cancelledIds.remove(instId)) {
                DesktopInstallOutcome.Cancelled
            } else {
                val raw = e.message.orEmpty()
                if (raw.contains("TASK_BUSY")) {
                    DesktopInstallOutcome.Busy
                } else {
                    val err = UiText.Res(R.string.desktop_status_x11_error, raw.take(140))
                    val finalLogs = synchronized(logRing) { logRing.toList() }
                    updateDesktop { cur ->
                        cur.copy(
                            desktopInstallLogs = finalLogs,
                            desktopInstallLogsByInstance = cur.desktopInstallLogsByInstance + (instId to finalLogs),
                            desktopInstallErrorByInstance = cur.desktopInstallErrorByInstance + (instId to err),
                        )
                    }
                    DesktopInstallOutcome.Failed(err)
                }
            }
        } finally {
            if (handle != null) activeHandles.remove(instId, handle)
            inFlightInstalls.remove(instId)
            if (claimedMaintenance) activeMaintenanceIds.remove(instId)
            updateDesktop { cur ->
                if (cur.desktopInstallInstanceId == instId) {
                    cur.copy(
                        desktopInstallInstanceId = null,
                        desktopInstallProfileId = null,
                        desktopInstallStage = null,
                        desktopInstallPkgCount = 0,
                        desktopInstallCancellable = false,
                    )
                } else {
                    cur
                }
            }
        }
    }
}
