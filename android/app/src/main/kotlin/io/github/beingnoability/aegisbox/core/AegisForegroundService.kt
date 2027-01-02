package io.github.beingnoability.aegisbox.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.beingnoability.aegisbox.BuildConfig
import io.github.beingnoability.aegisbox.MainActivity
import io.github.beingnoability.aegisbox.R
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds AegisBox's local DnsResolver bridge, manages race-free Screen-Off `cgroup.freeze` auto-power-save
 * for Balanced instances (+ helpers_<id> Xlorie slice), handles safe opt-in boot auto-start with true
 * 2-strike health verification, and exposes Notification quick actions synchronized with ViewModel.
 */
class AegisForegroundService : Service() {
    companion object {
        private const val CHANNEL_ID = "aegisbox_runtime"
        private const val NOTIF_ID = 1001
        const val ACTION_UPDATE_STATUS = "${BuildConfig.APPLICATION_ID}.UPDATE_STATUS"
        const val ACTION_FREEZE_ALL = "${BuildConfig.APPLICATION_ID}.ACTION_FREEZE_ALL"
        const val ACTION_THAW_ALL = "${BuildConfig.APPLICATION_ID}.ACTION_THAW_ALL"
        const val ACTION_STOP_ALL = "${BuildConfig.APPLICATION_ID}.ACTION_STOP_ALL"
        const val ACTION_BOOT_AUTOSTART = "${BuildConfig.APPLICATION_ID}.ACTION_BOOT_AUTOSTART"
        const val ACTION_REFRESH_LOCALE = "${BuildConfig.APPLICATION_ID}.ACTION_REFRESH_LOCALE"
        const val EXTRA_STATUS_TEXT = "status_text"
        const val EXTRA_HAS_FROZEN = "has_frozen"
        const val EXTRA_HAS_RUNNING = "has_running"
        const val EXTRA_RUNNING_COUNT = "running_count"
        const val EXTRA_FROZEN_COUNT = "frozen_count"
        const val EXTRA_STORAGE_GUARD = "storage_guard"

        @Volatile
        private var serviceActive: Boolean = false

        fun start(
            context: Context,
            statusText: String? = null,
            hasFrozen: Boolean = false,
            hasRunning: Boolean = true,
            runningCount: Int = -1,
            frozenCount: Int = -1,
            storageGuardPaused: Boolean = false,
        ) {
            val resolved = statusText ?: context.getString(R.string.notif_runtime_active)
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_STATUS_TEXT, resolved)
                putExtra(EXTRA_HAS_FROZEN, hasFrozen)
                putExtra(EXTRA_HAS_RUNNING, hasRunning)
                putExtra(EXTRA_RUNNING_COUNT, runningCount)
                putExtra(EXTRA_FROZEN_COUNT, frozenCount)
                putExtra(EXTRA_STORAGE_GUARD, storageGuardPaused)
            }
            context.startForegroundService(intent)
        }

        fun refreshLocale(context: Context) {
            if (!serviceActive) return
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_REFRESH_LOCALE
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun startForBootAutoStart(context: Context) {
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_BOOT_AUTOSTART
                putExtra(EXTRA_STATUS_TEXT, context.getString(R.string.notif_boot_starting))
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AegisForegroundService::class.java))
        }
    }

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aegis-fgs-worker").apply { isDaemon = true }
    }
    private val autoFrozenIds = ConcurrentHashMap.newKeySet<Int>()
    private val isScreenOff = AtomicBoolean(false)

    @Volatile
    private var pendingScreenOffTask: ScheduledFuture<*>? = null

    @Volatile
    private var lastStatusText: String = ""

    @Volatile
    private var hasFrozenInstances: Boolean = false

    @Volatile
    private var hasRunningInstances: Boolean = false

    @Volatile
    private var lastRunningCount: Int = -1

    @Volatile
    private var lastFrozenCount: Int = -1

    @Volatile
    private var lastStorageGuardPaused: Boolean = false

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SHUTDOWN) {
                val pending = goAsync()
                Thread {
                    try {
                        AegisRuntimeHolder.onDeviceShutdown()
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff.set(true)
                    scheduleScreenOffFreeze()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOff.set(false)
                    cancelAndThawAutoFrozen()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceActive = true
        AegisRuntimeHolder.init(applicationContext)
        runCatching { AegisRuntimeHolder.networkMonitor.start() }
        ensureChannel()
        ContextCompat.registerReceiver(
            this,
            shutdownReceiver,
            IntentFilter(Intent.ACTION_SHUTDOWN),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AegisRuntimeHolder.init(applicationContext)

        val text = intent?.getStringExtra(EXTRA_STATUS_TEXT)
            ?: lastStatusText.ifBlank { getString(R.string.notif_ready) }
        if (intent?.hasExtra(EXTRA_HAS_FROZEN) == true) {
            hasFrozenInstances = intent.getBooleanExtra(EXTRA_HAS_FROZEN, false)
        }
        if (intent?.hasExtra(EXTRA_HAS_RUNNING) == true) {
            hasRunningInstances = intent.getBooleanExtra(EXTRA_HAS_RUNNING, false)
        }
        if (intent?.hasExtra(EXTRA_RUNNING_COUNT) == true) {
            lastRunningCount = intent.getIntExtra(EXTRA_RUNNING_COUNT, -1)
        }
        if (intent?.hasExtra(EXTRA_FROZEN_COUNT) == true) {
            lastFrozenCount = intent.getIntExtra(EXTRA_FROZEN_COUNT, -1)
        }
        if (intent?.hasExtra(EXTRA_STORAGE_GUARD) == true) {
            lastStorageGuardPaused = intent.getBooleanExtra(EXTRA_STORAGE_GUARD, false)
        }
        val effectiveText = if (intent?.action == ACTION_REFRESH_LOCALE) {
            ensureChannel()
            formatCurrentSummaryText()
        } else {
            text
        }
        lastStatusText = effectiveText
        startForeground(NOTIF_ID, buildNotification(effectiveText), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        if (intent == null) {
            // Self-recovery after Android START_STICKY process restart off the Main thread
            // (DaemonClient's reconnect hook re-syncs live DNS port, net_relay.sock, host network state, and fallback proxy).
            worker.execute {
                runCatching {
                    val port = AegisRuntimeHolder.dnsServer.start()
                    runCatching { AegisRuntimeHolder.networkMonitor.start() }
                    runCatching { AegisRuntimeHolder.netRelay.start() }
                    if (!AegisRuntimeHolder.daemon.isConnected) {
                        AegisRuntimeHolder.daemon.startServerAndConnect(port)
                    }
                }
            }
        }

        when (intent?.action) {
            ACTION_FREEZE_ALL -> worker.execute { freezeAllRunning() }
            ACTION_THAW_ALL -> worker.execute { thawAllFrozen() }
            ACTION_STOP_ALL -> worker.execute { stopAllRunning() }
            ACTION_BOOT_AUTOSTART -> worker.execute { runBootAutoStart() }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ensureChannel()
        updateNotification(formatCurrentSummaryText())
    }

    override fun onDestroy() {
        serviceActive = false
        pendingScreenOffTask?.cancel(false)
        pendingScreenOffTask = null
        runCatching { unregisterReceiver(shutdownReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleScreenOffFreeze() {
        pendingScreenOffTask?.cancel(false)
        val delaySec = AegisRuntimeHolder.vault.getScreenOffFreezeDelaySec()
        if (delaySec <= 0 || !AegisRuntimeHolder.daemon.isConnected) return
        pendingScreenOffTask = worker.schedule({
            runCatching {
                if (!isScreenOff.get() || !AegisRuntimeHolder.daemon.isConnected) return@runCatching
                val configsById = AegisRuntimeHolder.vault.listConfigs().associateBy { it.id }
                val live = AegisRuntimeHolder.daemon.listInstances()
                var frozenCount = 0
                for (inst in live) {
                    if (!isScreenOff.get()) break
                    if (inst.isOci) continue // Never auto-freeze background OCI service containers on screen-off
                    if (inst.id in AegisRuntimeHolder.activeMaintenanceIds) continue // Exempt active desktop/package installs
                    val profile = configsById[inst.id]?.powerProfile ?: inst.powerProfile
                    if (inst.state == "Running" && profile == "balanced") {
                        runCatching {
                            AegisRuntimeHolder.daemon.freezeInstance(inst.id)
                            // Re-check immediately after RPC: if screen turned ON mid-RPC, thaw right back!
                            if (!isScreenOff.get()) {
                                runCatching { AegisRuntimeHolder.daemon.thawInstance(inst.id) }
                            } else {
                                autoFrozenIds.add(inst.id)
                                frozenCount++
                            }
                        }
                    }
                }
                if (frozenCount > 0 && isScreenOff.get()) {
                    hasFrozenInstances = true
                    updateNotification(getString(R.string.notif_power_save_paused, frozenCount))
                    AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
                }
            }
        }, delaySec.toLong(), TimeUnit.SECONDS)
    }

    private fun cancelAndThawAutoFrozen() {
        pendingScreenOffTask?.cancel(false)
        pendingScreenOffTask = null
        // ALWAYS enqueue thaw onto the single-threaded `worker` (never short-circuit on Main thread!),
        // guaranteeing strict serialization AFTER any in-flight screen-off freeze RPC!
        worker.execute {
            if (autoFrozenIds.isEmpty() || !AegisRuntimeHolder.daemon.isConnected) return@execute
            val liveById = runCatching { AegisRuntimeHolder.daemon.listInstances().associateBy { it.id } }
                .getOrDefault(emptyMap())
            val toThaw = autoFrozenIds.toList()
            autoFrozenIds.clear()
            var thawed = 0
            var storageGuardSkipped = false
            for (id in toThaw) {
                // Never auto-thaw an instance paused by Tier-2 Storage Guard on screen-on!
                if (liveById[id]?.storageGuardFrozen == true) {
                    storageGuardSkipped = true
                    continue
                }
                runCatching {
                    AegisRuntimeHolder.daemon.thawInstance(id)
                    AegisRuntimeHolder.vault.listConfigs().firstOrNull { it.id == id }?.let { fresh ->
                        DistroMirrorApplier.syncInstanceMirrorIfNeeded(AegisRuntimeHolder.daemon, AegisRuntimeHolder.vault, fresh)
                    }
                    thawed++
                }
            }
            if (thawed > 0 || storageGuardSkipped) {
                hasFrozenInstances = storageGuardSkipped || liveById.values.any { it.storageGuardFrozen }
                hasRunningInstances = thawed > 0 || hasRunningInstances
                val summary = if (hasFrozenInstances && thawed == 0) {
                    getString(R.string.notif_summary_storage_guard)
                } else {
                    getString(R.string.notif_resumed_count, thawed)
                }
                updateNotification(summary)
                AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
            }
        }
    }

    private fun freezeAllRunning() {
        if (!AegisRuntimeHolder.daemon.isConnected) return
        runCatching {
            var count = 0
            for (inst in AegisRuntimeHolder.daemon.listInstances()) {
                if (inst.state == "Running") {
                    runCatching {
                        AegisRuntimeHolder.daemon.freezeInstance(inst.id)
                        count++
                    }
                }
            }
            hasFrozenInstances = count > 0 || hasFrozenInstances
            hasRunningInstances = false
            updateNotification(getString(R.string.notif_paused_count, count))
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun thawAllFrozen() {
        if (!AegisRuntimeHolder.daemon.isConnected) return
        runCatching {
            autoFrozenIds.clear()
            var count = 0
            var failedFrozen = 0
            for (inst in AegisRuntimeHolder.daemon.listInstances()) {
                if (inst.state == "Frozen") {
                    val ok = runCatching {
                        AegisRuntimeHolder.daemon.thawInstance(inst.id)
                        if (!inst.isOci) {
                            AegisRuntimeHolder.vault.listConfigs().firstOrNull { it.id == inst.id }?.let { fresh ->
                                DistroMirrorApplier.syncInstanceMirrorIfNeeded(AegisRuntimeHolder.daemon, AegisRuntimeHolder.vault, fresh)
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (ok) count++ else failedFrozen++
                }
            }
            hasFrozenInstances = failedFrozen > 0
            if (count > 0) hasRunningInstances = true
            val summary = if (count == 0 && failedFrozen > 0) {
                getString(R.string.notif_summary_storage_guard)
            } else {
                getString(R.string.notif_resumed_count, count)
            }
            updateNotification(summary)
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun stopAllRunning() {
        if (!AegisRuntimeHolder.daemon.isConnected) return
        runCatching {
            autoFrozenIds.clear()
            // Notify ViewModel FIRST to detach local PTY/Desktop handles cleanly, and always stop
            // process-scoped AAudio bridges directly (works even when MainActivity is closed).
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = true)
            runCatching { AegisRuntimeHolder.container.audioBridges.stopAll() }
            var count = 0
            for (inst in AegisRuntimeHolder.daemon.listInstances()) {
                if (inst.state == "Stopped") continue
                runCatching {
                    if (inst.isOci) {
                        AegisRuntimeHolder.vault.setOciContainerManuallyStopped(inst.id, true)
                    }
                    AegisRuntimeHolder.daemon.stopInstance(inst.id)
                    count++
                }
            }
            for (pod in AegisRuntimeHolder.daemon.listPods()) {
                runCatching { AegisRuntimeHolder.daemon.stopPod(pod.podId) }
            }
            hasFrozenInstances = false
            hasRunningInstances = false
            updateNotification(getString(R.string.notif_stopped_count, count))
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun runBootAutoStart() {
        val vault = AegisRuntimeHolder.vault
        val allLinuxConfigs = vault.listConfigs()
        val allOciContainers = vault.listOciContainers()
        val targets = allLinuxConfigs.filter { it.autoStart }
        val ociTargets = allOciContainers
            .filter { it.restartPolicy == "unless_stopped" && !it.manuallyStopped }
        if (targets.isEmpty() && ociTargets.isEmpty()) {
            vault.markBootHealthy()
            return
        }
        val dnsPort = AegisRuntimeHolder.dnsServer.start()
        runCatching { AegisRuntimeHolder.networkMonitor.start() }
        val proxy = AegisRuntimeHolder.vpnProxy
        val (relaySock, relayTok) = runCatching { AegisRuntimeHolder.netRelay.start() }.getOrNull() ?: (null to null)
        if (!AegisRuntimeHolder.daemon.isConnected) {
            AegisRuntimeHolder.daemon.startServerAndConnect(dnsPort, null)
        }
        // Wait up to 12 seconds for aegisd to complete reverse-connect handshake
        var waited = 0
        while (!AegisRuntimeHolder.daemon.isConnected && waited < 24) {
            Thread.sleep(500)
            waited++
        }
        if (!AegisRuntimeHolder.daemon.isConnected) {
            updateNotification(getString(R.string.notif_boot_failed))
            return
        }
        if (relaySock != null && relayTok != null) {
            runCatching { AegisRuntimeHolder.daemon.updateNetRelay(relaySock, relayTok) }
        }
        val netSnap = AegisRuntimeHolder.networkMonitor.state.value
        runCatching {
            AegisRuntimeHolder.daemon.updateHostNetworkState(
                hasIpv6 = netSnap.hasIpv6,
                networkGeneration = netSnap.networkGeneration,
                systemHttpProxy = netSnap.systemHttpProxy,
            )
        }
        val probeHasTproxy = runCatching {
            org.json.JSONObject(AegisRuntimeHolder.daemon.probeRawJson()).optBoolean("has_netns_tproxy", false)
        }.getOrDefault(false)
        val vpnUp = proxy.isAndroidVpnActive()
        val needsFallbackProxy = targets.any { it.networkMode == "host_shared" || !probeHasTproxy } ||
            ociTargets.any {
                (it.networkMode == "isolated_net_ns" && !probeHasTproxy) ||
                    (it.networkMode != "isolated_net_ns" && vpnUp)
            }
        if (needsFallbackProxy) {
            runCatching { proxy.start() }
            proxy.unixBridgeEndpoint()?.let { (sockPath, tok) ->
                runCatching { AegisRuntimeHolder.daemon.updateVpnProxyBridge(sockPath, tok) }
            }
        }
        val hostSharedProxyUrl = if (needsFallbackProxy && (vpnUp || android.os.Build.VERSION.SDK_INT >= 35)) {
            proxy.httpProxyUrl().takeIf { it.isNotBlank() }
        } else {
            null
        }
        val ociFallbackProxyUrl = if (needsFallbackProxy && !probeHasTproxy) {
            proxy.httpProxyUrl().takeIf { it.isNotBlank() }
        } else {
            null
        }
        val masterToken = AegisRuntimeHolder.tokenManager.getOrCreateToken()
        var started = 0
        for (cfg in targets) {
            runCatching {
                val drvDir = vault.resolveEffectiveDriverDir(cfg)?.absolutePath
                val audioTok = AegisRuntimeHolder.container.audioBridges.startForInstance(cfg.id)
                val sudoTok = if (cfg.sudoPolicy == "require_token") {
                    TokenDeriver.deriveSudoToken(masterToken, cfg.id)
                } else {
                    null
                }
                val ociCtlTok = if (cfg.enableOciCtl) {
                    TokenDeriver.deriveOciCtlToken(masterToken, cfg.id)
                } else {
                    null
                }
                val validSshKeys = SshKeyTools.sanitizeAuthorizedKeys(cfg.ssh.authorizedKeys)
                val usedPorts = SshKeyTools.collectUsedTcpPortsExcluding(cfg.id, allLinuxConfigs, allOciContainers)
                val effPort = SshKeyTools.resolveEffectivePort(cfg.id, cfg.ssh.port)
                val willStartSsh = cfg.ssh.enabled && validSshKeys.isNotEmpty() && effPort !in usedPorts
                val useTransparent = cfg.networkMode != "host_shared" && probeHasTproxy
                val publishedPorts = if (useTransparent && willStartSsh) {
                    listOf(OciPortConfig(hostPort = effPort, containerPort = effPort, protocol = "tcp", bindLan = cfg.ssh.bindLan))
                } else {
                    emptyList()
                }
                AegisRuntimeHolder.daemon.startInstance(
                    cfg = cfg,
                    dnsPort = dnsPort,
                    audioToken = audioTok,
                    driverOverlayDir = drvDir,
                    sudoToken = sudoTok,
                    proxyUrl = if (useTransparent) null else hostSharedProxyUrl,
                    ociCtlToken = ociCtlTok,
                    netRelaySockPath = relaySock,
                    netRelayToken = relayTok,
                    publishedPorts = publishedPorts,
                )
                runCatching { DistroMirrorApplier.syncInstanceMirrorIfNeeded(AegisRuntimeHolder.daemon, vault, cfg) }
                if (willStartSsh) {
                    runCatching {
                        val probeRes = AegisRuntimeHolder.daemon.execCommand(
                            id = cfg.id,
                            laneB = false,
                            argv = listOf("/bin/sh", "-c", DistroSshProfiles.buildProbeScript()),
                        )
                        val probe = if (probeRes.exitCode == 0) DistroSshProfiles.parseProbeOutput(probeRes.stdout) else null
                        if (probe != null && probe.installed) {
                            AegisRuntimeHolder.daemon.execCommand(
                                id = cfg.id,
                                laneB = false,
                                argv = listOf("/bin/sh", "-c", DistroSshProfiles.buildSyncAuthorizedKeysScript(validSshKeys)),
                            )
                            if (!probe.running) {
                                DistroSshProfiles.buildStartDropbearScript(
                                    instanceId = cfg.id,
                                    port = effPort,
                                    bindLan = cfg.ssh.bindLan,
                                    authorizedKeys = validSshKeys,
                                    inPrivateNetNs = useTransparent,
                                )?.let { script ->
                                    AegisRuntimeHolder.daemon.execCommand(
                                        id = cfg.id,
                                        laneB = false,
                                        argv = listOf("/bin/sh", "-c", script),
                                    )
                                }
                            }
                        }
                    }
                }
                started++
            }
        }
        // Start opted-in `unless_stopped` OCI containers (Keystore unlocked post-BOOT_COMPLETED)
        // Uses shared Fail-Closed resolveContainerEnv() so missing Keystore secrets NEVER boot passwordless!
        val podRecordsById = vault.listOciPods().associateBy { it.podId }
        val createdPods = HashSet<String>()
        val podStartedCounts = HashMap<String, Int>()
        for (oct in ociTargets) {
            runCatching {
                val pid = oct.podId?.takeIf { it.isNotBlank() }
                if (pid != null && createdPods.add(pid)) {
                    AegisRuntimeHolder.daemon.createPod(
                        podId = pid,
                        name = podRecordsById[pid]?.name ?: pid,
                        dnsPort = dnsPort,
                        proxyUrl = ociFallbackProxyUrl,
                        netRelaySockPath = relaySock,
                        netRelayToken = relayTok,
                    )
                }
                val mergedEnv = AegisRuntimeHolder.ociSecrets.resolveContainerEnv(oct)
                val effProxy = if (oct.networkMode == "isolated_net_ns") ociFallbackProxyUrl else hostSharedProxyUrl
                AegisRuntimeHolder.daemon.startOciContainer(
                    cfg = oct,
                    dnsPort = dnsPort,
                    proxyUrl = effProxy,
                    vaultMgr = vault,
                    resolvedEnv = mergedEnv,
                    netRelaySockPath = relaySock,
                    netRelayToken = relayTok,
                )
                if (pid != null) {
                    podStartedCounts[pid] = (podStartedCounts[pid] ?: 0) + 1
                }
                started++
            }
        }
        // Roll back any empty Pod whose auto-start members all failed (e.g. missing Keystore secret)
        for (pid in createdPods) {
            if ((podStartedCounts[pid] ?: 0) == 0) {
                runCatching { AegisRuntimeHolder.daemon.stopPod(pid) }
            }
        }
        val totalTargets: Int = targets.size + ociTargets.size
        val startedCount: Int = started
        hasRunningInstances = startedCount > 0
        hasFrozenInstances = false
        updateNotification(getString(R.string.notif_boot_done, startedCount, totalTargets))
        AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        // ONLY confirm boot health after 15s if at least one healthy (non-crash-looping, 0 restarts) target remains alive!
        if (started > 0) {
            worker.schedule({
                runCatching {
                    if (AegisRuntimeHolder.daemon.isConnected) {
                        val live = AegisRuntimeHolder.daemon.listInstances()
                        if (live.any {
                                (it.state == "Running" || it.state == "Frozen") &&
                                    !it.ociCrashLoop &&
                                    it.ociRestartCount == 0
                            }
                        ) {
                            AegisRuntimeHolder.vault.markBootHealthy()
                        }
                    }
                }
            }, 15L, TimeUnit.SECONDS)
        }
    }

    private fun formatCurrentSummaryText(): String = when {
        lastStorageGuardPaused -> getString(R.string.notif_summary_storage_guard)
        lastRunningCount > 0 && lastFrozenCount > 0 ->
            getString(R.string.notif_summary_running_paused, lastRunningCount, lastFrozenCount)
        lastRunningCount > 0 -> getString(R.string.notif_summary_running, lastRunningCount)
        lastFrozenCount > 0 -> getString(R.string.notif_summary_paused, lastFrozenCount)
        lastRunningCount == 0 && lastFrozenCount == 0 -> getString(R.string.notif_summary_idle)
        else -> getString(R.string.notif_runtime_active)
    }

    private fun updateNotification(text: String) {
        lastStatusText = text
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
        }
        nm.createNotificationChannel(channel)
    }

    private fun serviceActionPi(action: String, reqCode: Int): PendingIntent =
        PendingIntent.getForegroundService(
            this,
            reqCode,
            Intent(this, AegisForegroundService::class.java).apply { this.action = action },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aegis)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
        if (hasFrozenInstances) {
            builder.addAction(0, getString(R.string.notif_action_resume), serviceActionPi(ACTION_THAW_ALL, 12))
            if (hasRunningInstances) {
                builder.addAction(0, getString(R.string.notif_action_freeze), serviceActionPi(ACTION_FREEZE_ALL, 11))
            }
        } else {
            builder.addAction(0, getString(R.string.notif_action_freeze), serviceActionPi(ACTION_FREEZE_ALL, 11))
        }
        builder.addAction(0, getString(R.string.notif_action_stop_all), serviceActionPi(ACTION_STOP_ALL, 13))
        return builder.build()
    }
}
