package io.github.beingnoability.aegisbox.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DaemonShutdownOutcome
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.VaultStore
import io.github.beingnoability.aegisbox.core.VaultWipeResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Payload delivered on Main after local services are stopped, vault is wiped, and UI state is reset. */
data class TracelessUninstallPayload(
    val deleteIntent: Intent,
    val wipeResult: VaultWipeResult,
    val daemonOutcome: DaemonShutdownOutcome,
)

/**
 * Coordinates Red Line #3 one-tap "Clear Data & Uninstall":
 * 1. Guards against concurrent re-entrancy and bumps [wipeEpoch] so in-flight pre-wipe coroutines
 *    cannot resurrect ghost hosts/containers.
 * 2. Stops connected OR orphaned `aegisd` via [DaemonGateway.shutdownDaemonOrCatchOrphan] (which
 *    restores `media_rw_data_file` labels and removes root-owned `X11-unix/` dirs) BEFORE wiping.
 * 3. Verifies disk deletion via [VaultStore.wipeAllVaultData], clears Keystore secrets (preserving
 *    `ctrl_token.enc` only if an orphan daemon could not be confirmed stopped), resets ALL in-memory
 *    UI & sub-controller state, and builds an `ACTION_DELETE` Intent with `EXTRA_RETURN_RESULT`
 *    (without `FLAG_ACTIVITY_NEW_TASK` so `StartActivityForResult` delivers real Cancel/Failure codes).
 */
class TracelessUninstallCoordinator(
    private val packageName: String,
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<AegisUiState>,
    private val wipeEpoch: AtomicLong,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val secretVault: SecretVault,
    private val onCancelActiveOperations: () -> Unit,
    private val onStopLocalRuntime: suspend () -> Unit,
    private val onWipeControlToken: () -> Unit,
    private val onResetSubControllers: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    companion object {
        fun buildUninstallIntent(packageName: String, forActivityResult: Boolean = true): Intent =
            Intent(Intent.ACTION_DELETE, Uri.fromParts("package", packageName, null)).apply {
                putExtra(Intent.EXTRA_RETURN_RESULT, true)
                if (!forActivityResult) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }

        fun buildAppDetailsFallbackIntent(packageName: String): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        /**
         * Pure UI-state reset applied immediately after disk wipe so cancelling Android's uninstall
         * prompt NEVER leaves ghost Linux hosts, OCI containers, or stale live statuses on screen.
         */
        fun resetUiStateAfterWipe(
            cur: AegisUiState,
            hostStorage: HostStorageSnapshot,
            wipeResult: VaultWipeResult,
        ): AegisUiState {
            val base = AegisUiState(
                selectedTab = cur.selectedTab,
                workspaceMode = 0,
                daemonConnected = false,
                statusBanner = null,
                statusEventId = cur.statusEventId,
                busy = false,
                dnsPort = 0,
                vpnProxyMode = "auto",
                vpnActive = cur.vpnActive,
                vpnProxyPort = 0,
                displayRefreshHz = cur.displayRefreshHz,
                themeMode = cur.themeMode,
                appLanguageMode = cur.appLanguageMode,
                hostStorage = hostStorage,
                hostHasIpv6 = cur.hostHasIpv6,
                deviceArch = cur.deviceArch,
            )
            return if (!wipeResult.allDeleted) {
                base.withBanner(
                    UiText.Res(R.string.msg_uninstall_partial_warning, wipeResult.remainingPaths.size),
                    busy = false,
                )
            } else {
                base
            }
        }
    }

    private val uninstallInProgress = AtomicBoolean(false)

    fun prepareTracelessUninstall(onReady: (TracelessUninstallPayload) -> Unit) {
        if (!uninstallInProgress.compareAndSet(false, true)) return
        wipeEpoch.incrementAndGet()
        runCatching { onCancelActiveOperations() }
        stateFlow.update { it.withBusy(UiText.Res(R.string.msg_uninstall_cleaning)) }

        scope.launch(ioDispatcher) {
            try {
                // 1. Stop active OR passively-caught orphan aegisd BEFORE deleting runRoot/ctrl.sock
                val daemonOutcome = runCatching { daemon.shutdownDaemonOrCatchOrphan() }
                    .getOrDefault(DaemonShutdownOutcome.NO_PEER_CONNECTED_ON_LOCK)

                // 2. Tear down PTYs, desktop surface, displays, audio, local bridges & foreground service
                runCatching { onStopLocalRuntime() }

                // 3. Verified non-symlink disk wipe of vault/ and cache/run/
                val wipeResult = runCatching { vault.wipeAllVaultData() }
                    .getOrElse { VaultWipeResult(allDeleted = false, remainingPaths = listOf(vault.vaultRoot.absolutePath)) }

                // 4. Clear OCI secret store Keystore alias; clear ctrl_token ONLY when daemon stop & wipe succeeded
                runCatching { secretVault.wipeKeystoreKey() }
                if (daemonOutcome != DaemonShutdownOutcome.NO_PEER_CONNECTED_ON_LOCK && wipeResult.allDeleted) {
                    runCatching { onWipeControlToken() }
                }

                val freshHostStorage = DiskStorageStats.fromProbeOrFallback(null, vault.vaultRoot)
                val delIntent = buildUninstallIntent(packageName, forActivityResult = true)

                withContext(mainDispatcher) {
                    stateFlow.update { cur ->
                        resetUiStateAfterWipe(cur, freshHostStorage, wipeResult)
                    }
                    runCatching { onResetSubControllers() }
                    onReady(TracelessUninstallPayload(delIntent, wipeResult, daemonOutcome))
                }
            } finally {
                uninstallInProgress.set(false)
            }
        }
    }
}
