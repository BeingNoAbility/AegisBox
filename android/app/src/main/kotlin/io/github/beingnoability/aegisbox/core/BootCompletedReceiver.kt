package io.github.beingnoability.aegisbox.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Safe Opt-In `ACTION_BOOT_COMPLETED` Receiver (Red Line #1 compliant: strictly App-side,
 * ZERO `/data/adb/boot-completed.d/` or KernelSU boot scripts!).
 *
 * Protected by a persistent 2-strike crash-loop circuit breaker in `vault/boot_guard.json`:
 * if 2 consecutive boot launches fail to confirm health within 15 seconds, auto-start disables
 * itself automatically until the user manually resets it in Diagnostics.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        AegisRuntimeHolder.init(appCtx)
        val vault = AegisRuntimeHolder.vault
        if (!vault.isBootAutoStartGlobalEnabled()) return
        if (vault.isBootCircuitBreakerTripped()) return
        if (AegisRuntimeHolder.daemon.isConnected) return
        val autoStartTargets = vault.listConfigs().filter { it.autoStart }
        val ociAutoStartTargets = vault.listOciContainers()
            .filter { it.restartPolicy == "unless_stopped" && !it.manuallyStopped }
        if (autoStartTargets.isEmpty() && ociAutoStartTargets.isEmpty()) return

        // True 2-strike circuit breaker check before touching su/aegisd!
        if (!vault.recordBootAttempt()) {
            return
        }
        runCatching { AegisForegroundService.startForBootAutoStart(appCtx) }
    }
}
