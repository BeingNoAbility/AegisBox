package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DesktopInstallProgress
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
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
) {
    companion object {
        private const val MAX_LOG_LINES = 80
        private val ANSI_CSI_RE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    }

    private val activeHandles = ConcurrentHashMap<Int, ExecStreamHandle>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<Int>()

    fun isInstalling(instId: Int): Boolean = activeHandles.containsKey(instId)

    /** Probe installed desktop profiles, guest `/` free MiB, and package manager on a running instance. */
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
                    desktopInstallError = null,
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

    fun clearInstanceProbeCache(instId: Int) {
        updateDesktop { cur ->
            cur.copy(
                installedDesktopProfilesByInstance = cur.installedDesktopProfilesByInstance - instId,
                guestFreeMbByInstance = cur.guestFreeMbByInstance - instId,
                guestPackageManagerByInstance = cur.guestPackageManagerByInstance - instId,
            )
        }
    }

    /**
     * Cancel an active streaming desktop installation for [instId].
     * Closes the reverse-connect Unix socket immediately so `aegisd` terminates the guest process
     * group cleanly (`SIGTERM` 4s grace -> `SIGKILL`), never interrupting `ctrl.sock`.
     */
    fun cancelInstall(instId: Int): Boolean {
        cancelledIds.add(instId)
        val handle = activeHandles.remove(instId)
        handle?.cancel()
        updateDesktop { cur ->
            if (cur.desktopInstallInstanceId == instId) {
                cur.copy(
                    desktopInstallInstanceId = null,
                    desktopInstallProfileId = null,
                    desktopInstallStage = null,
                    desktopInstallProgress = 0f,
                    desktopInstallDetail = "",
                    desktopInstallCancellable = false,
                    desktopInstallError = null,
                )
            } else {
                cur
            }
        }
        return handle != null
    }

    /**
     * Execute dual-side space preflight + streaming `ExecStream` installation of [profileId] on
     * running instance [instId]. Persists [profileId] as the instance default and runs `FITRIM`
     * + `RefreshXlorieXkb` automatically on success.
     */
    suspend fun installProfileSuspend(instId: Int, profileId: String): DesktopInstallOutcome {
        val pid = DesktopProfiles.normalizeId(profileId)
        val spec = DesktopProfiles.specFor(pid)
        if (!daemon.isConnected) {
            return DesktopInstallOutcome.Failed(UiText.Res(R.string.msg_connect_first))
        }
        if (activeHandles.containsKey(instId)) {
            return DesktopInstallOutcome.Busy
        }

        // Dual-side preflight space & package-manager check before starting download
        val hostStorage = hostStorageProvider()
        if (hostStorage.totalBytes > 0L) {
            val hostHeadroomMb = ((hostStorage.availBytes - hostStorage.reserveBytes).coerceAtLeast(0L)) / DiskStorageStats.MIB
            if (hostHeadroomMb < spec.minHostHeadroomMb.toLong()) {
                val err = UiText.Res(R.string.de_err_host_space, hostHeadroomMb, spec.minHostHeadroomMb)
                updateDesktop { it.copy(desktopInstallError = err) }
                return DesktopInstallOutcome.Failed(err)
            }
        }
        val probe = probeGuestDesktopEnvSync(instId)
        if (probe != null) {
            if (probe.packageManager == "unknown") {
                val err = UiText.Res(R.string.de_err_unsupported_pm)
                updateDesktop { it.copy(desktopInstallError = err) }
                return DesktopInstallOutcome.Failed(err)
            }
            if (probe.freeMb > 0L && probe.freeMb < spec.minGuestFreeMb.toLong()) {
                val err = UiText.Res(R.string.de_err_guest_space, probe.freeMb, spec.minGuestFreeMb)
                updateDesktop { it.copy(desktopInstallError = err) }
                return DesktopInstallOutcome.Failed(err)
            }
        }

        cancelledIds.remove(instId)
        activeMaintenanceIds.add(instId)
        val logRing = ArrayDeque<String>(MAX_LOG_LINES + 1)
        val progressRef = AtomicReference(DesktopInstallProgress(DesktopInstallStage.PREPARING, 0.06f, ""))
        var lastUiEmitMs = 0L

        updateDesktop {
            it.copy(
                desktopInstallInstanceId = instId,
                desktopInstallProfileId = pid,
                desktopInstallStage = DesktopInstallStage.PREPARING,
                desktopInstallProgress = 0.06f,
                desktopInstallDetail = "",
                desktopInstallLogs = emptyList(),
                desktopInstallCancellable = true,
                desktopInstallError = null,
            )
        }

        var handle: ExecStreamHandle? = null
        return try {
            handle = daemon.openExecStream(
                id = instId,
                laneB = true,
                argv = listOf("/bin/sh", "-c", DesktopProfiles.installProfileScript(pid)),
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
                                    desktopInstallDetail = next.detailLine,
                                    desktopInstallLogs = snapshotLogs,
                                )
                            } else {
                                cur
                            }
                        }
                    }
                },
            )
            val prev = activeHandles.putIfAbsent(instId, handle)
            if (prev != null) {
                runCatching { handle.cancel() }
                return DesktopInstallOutcome.Busy
            }

            val exitCode = runInterruptible(Dispatchers.IO) { handle.awaitExit(1_200_000L) }
            if (cancelledIds.remove(instId)) {
                return DesktopInstallOutcome.Cancelled
            }
            if (exitCode != 0) {
                val tail = synchronized(logRing) { logRing.lastOrNull().orEmpty() }.take(140)
                val err = UiText.Res(R.string.desktop_status_x11_install_failed, exitCode, tail)
                val finalLogs = synchronized(logRing) { logRing.toList() }
                updateDesktop {
                    it.copy(
                        desktopInstallLogs = finalLogs,
                        desktopInstallError = err,
                    )
                }
                return DesktopInstallOutcome.Failed(err)
            }

            // Post-install maintenance: reclaim sparse package-cache holes, refresh Xlorie XKB, persist profile
            updateDesktop {
                it.copy(
                    desktopInstallStage = DesktopInstallStage.CONFIGURING,
                    desktopInstallProgress = 0.96f,
                )
            }
            runCatching { daemon.trimInstance(instId) }
            val xlorieRestarted = runCatching { daemon.refreshXlorieXkb(instId) }.getOrDefault(false)
            vault.updateInstanceDesktopProfile(instId, pid)
            onConfigsMutated()
            probeGuestDesktopEnvSync(instId)
            onRefreshTelemetry()

            val finalLogs = synchronized(logRing) { logRing.toList() }
            updateDesktop {
                it.copy(
                    activeDesktopProfile = pid,
                    desktopInstallProgress = 1.0f,
                    desktopInstallLogs = finalLogs,
                    desktopInstallError = null,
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
                    updateDesktop { it.copy(desktopInstallError = err) }
                    DesktopInstallOutcome.Failed(err)
                }
            }
        } finally {
            activeHandles.remove(instId, handle)
            activeMaintenanceIds.remove(instId)
            updateDesktop { cur ->
                if (cur.desktopInstallInstanceId == instId) {
                    cur.copy(
                        desktopInstallInstanceId = null,
                        desktopInstallProfileId = null,
                        desktopInstallStage = null,
                        desktopInstallCancellable = false,
                    )
                } else {
                    cur
                }
            }
        }
    }
}
