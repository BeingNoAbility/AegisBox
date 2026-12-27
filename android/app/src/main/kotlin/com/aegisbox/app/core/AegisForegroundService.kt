package com.aegisbox.app.core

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
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aegisbox.app.MainActivity
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
        const val ACTION_UPDATE_STATUS = "com.aegisbox.app.UPDATE_STATUS"
        const val ACTION_FREEZE_ALL = "com.aegisbox.app.ACTION_FREEZE_ALL"
        const val ACTION_THAW_ALL = "com.aegisbox.app.ACTION_THAW_ALL"
        const val ACTION_STOP_ALL = "com.aegisbox.app.ACTION_STOP_ALL"
        const val ACTION_BOOT_AUTOSTART = "com.aegisbox.app.ACTION_BOOT_AUTOSTART"
        const val EXTRA_STATUS_TEXT = "status_text"

        fun start(context: Context, statusText: String = "AegisBox runtime active") {
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            context.startForegroundService(intent)
        }

        fun startForBootAutoStart(context: Context) {
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_BOOT_AUTOSTART
                putExtra(EXTRA_STATUS_TEXT, "Boot auto-start: launching opted-in containers...")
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
    private var lastStatusText: String = "AegisBox daemon & DNS bridge ready"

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
        AegisRuntimeHolder.init(applicationContext)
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
        if (intent == null) {
            // Self-recovery after Android START_STICKY process restart (keeps DNS, VPN proxy, NetRelay & daemon IPC alive!)
            val port = AegisRuntimeHolder.dnsServer.start()
            runCatching { AegisRuntimeHolder.vpnProxy.start() }
            runCatching { AegisRuntimeHolder.netRelay.start() }
            if (!AegisRuntimeHolder.daemon.isConnected) {
                AegisRuntimeHolder.daemon.startServerAndConnect(port) { connected, _ ->
                    if (connected) {
                        worker.execute {
                            runCatching {
                                val proxyUrl = AegisRuntimeHolder.vpnProxy.httpProxyUrl().takeIf { it.isNotBlank() }
                                if (proxyUrl != null) {
                                    for (inst in AegisRuntimeHolder.daemon.listInstances()) {
                                        if (inst.state == "Running" && inst.isOci && inst.ociNetworkMode == "isolated_net_ns") {
                                            runCatching { AegisRuntimeHolder.daemon.updateProxyUrl(inst.id, proxyUrl) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val text = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: lastStatusText
        lastStatusText = text
        startForeground(NOTIF_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        when (intent?.action) {
            ACTION_FREEZE_ALL -> worker.execute { freezeAllRunning() }
            ACTION_THAW_ALL -> worker.execute { thawAllFrozen() }
            ACTION_STOP_ALL -> worker.execute { stopAllRunning() }
            ACTION_BOOT_AUTOSTART -> worker.execute { runBootAutoStart() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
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
                    updateNotification("Power Save: auto-froze $frozenCount Balanced container(s)")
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
            val toThaw = autoFrozenIds.toList()
            autoFrozenIds.clear()
            var thawed = 0
            for (id in toThaw) {
                runCatching {
                    AegisRuntimeHolder.daemon.thawInstance(id)
                    thawed++
                }
            }
            if (thawed > 0) {
                updateNotification("Woke $thawed Balanced container(s) on screen-on")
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
            updateNotification("Froze $count running container(s)")
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun thawAllFrozen() {
        if (!AegisRuntimeHolder.daemon.isConnected) return
        runCatching {
            autoFrozenIds.clear()
            var count = 0
            for (inst in AegisRuntimeHolder.daemon.listInstances()) {
                if (inst.state == "Frozen") {
                    runCatching {
                        AegisRuntimeHolder.daemon.thawInstance(inst.id)
                        count++
                    }
                }
            }
            updateNotification("Thawed $count frozen container(s)")
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun stopAllRunning() {
        if (!AegisRuntimeHolder.daemon.isConnected) return
        runCatching {
            autoFrozenIds.clear()
            // Notify ViewModel FIRST to detach local PTY/Desktop/Audio handles cleanly
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = true)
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
            updateNotification("Stopped $count container(s) cleanly (0 tasks)")
            AegisRuntimeHolder.notifyRuntimeEvent(stoppedAll = false)
        }
    }

    private fun deriveDeterministicToken(scope: String, instId: Int, trimLen: Int = 64): String {
        val base = AegisRuntimeHolder.tokenManager.getOrCreateToken()
        val hex = MessageDigest.getInstance("SHA-256")
            .digest("$base:$scope:$instId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return if (trimLen < hex.length) hex.take(trimLen) else hex
    }

    private fun runBootAutoStart() {
        val vault = AegisRuntimeHolder.vault
        val targets = vault.listConfigs().filter { it.autoStart }
        val ociTargets = vault.listOciContainers()
            .filter { it.restartPolicy == "unless_stopped" && !it.manuallyStopped }
        if (targets.isEmpty() && ociTargets.isEmpty()) {
            vault.markBootHealthy()
            return
        }
        val dnsPort = AegisRuntimeHolder.dnsServer.start()
        val proxy = AegisRuntimeHolder.vpnProxy
        runCatching { proxy.start() }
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
            updateNotification("Boot auto-start failed: aegisd unavailable")
            return
        }
        val proxyUrl = if (proxy.isAndroidVpnActive()) proxy.httpProxyUrl().takeIf { it.isNotBlank() } else null
        val ociAlwaysProxyUrl = proxy.httpProxyUrl().takeIf { it.isNotBlank() }
        var started = 0
        for (cfg in targets) {
            runCatching {
                val drvDir = vault.driverProfileDir(cfg.driverProfile)?.absolutePath
                val audioTok = deriveDeterministicToken("audio", cfg.id, 64)
                val sudoTok = if (cfg.sudoPolicy == "require_token") {
                    deriveDeterministicToken("sudo", cfg.id, 32)
                } else {
                    null
                }
                val ociCtlTok = if (cfg.enableOciCtl) {
                    deriveDeterministicToken("ocictl", cfg.id, 64)
                } else {
                    null
                }
                AegisRuntimeHolder.daemon.startInstance(
                    cfg = cfg,
                    dnsPort = dnsPort,
                    enableGpu = cfg.gpuMode != "track3_software",
                    audioToken = audioTok,
                    driverOverlayDir = drvDir,
                    sudoToken = sudoTok,
                    proxyUrl = proxyUrl,
                    ociCtlToken = ociCtlTok,
                )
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
                        proxyUrl = ociAlwaysProxyUrl,
                        netRelaySockPath = relaySock,
                        netRelayToken = relayTok,
                    )
                }
                val mergedEnv = AegisRuntimeHolder.ociSecrets.resolveContainerEnv(oct)
                val effProxy = if (oct.networkMode == "isolated_net_ns") ociAlwaysProxyUrl else proxyUrl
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
        val totalTargets = targets.size + ociTargets.size
        updateNotification("Boot auto-start: $started/$totalTargets container(s) online")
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

    private fun updateNotification(text: String) {
        lastStatusText = text
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AegisBox Linux Host",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows running AegisBox container status, local DNS bridge & quick controls"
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("AegisBox")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(0, "Freeze", serviceActionPi(ACTION_FREEZE_ALL, 11))
            .addAction(0, "Thaw", serviceActionPi(ACTION_THAW_ALL, 12))
            .addAction(0, "Stop All", serviceActionPi(ACTION_STOP_ALL, 13))
            .build()
    }
}

/**
 * Process-wide singleton holding VaultManager, AegisDnsServer, DaemonClient, and runtime sync listeners
 * across configuration changes and background ForegroundService actions.
 */
object AegisRuntimeHolder {
    @Volatile
    private var initialized = false

    private val runtimeListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    lateinit var vault: VaultManager
        private set
    lateinit var tokenManager: KeystoreTokenManager
        private set
    lateinit var ociSecrets: OciSecretStore
        private set
    lateinit var dnsServer: AegisDnsServer
        private set
    lateinit var vpnProxy: AegisVpnProxy
        private set
    lateinit var netRelay: AegisNetRelay
        private set
    lateinit var daemon: DaemonClient
        private set

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext
        vault = VaultManager(appCtx)
        tokenManager = KeystoreTokenManager(appCtx)
        ociSecrets = OciSecretStore(vault)
        dnsServer = AegisDnsServer(appCtx)
        vpnProxy = AegisVpnProxy(appCtx, tokenManager)
        netRelay = AegisNetRelay(appCtx, vault, tokenManager)
        daemon = DaemonClient(appCtx, vault, tokenManager)
        initialized = true
    }

    fun addRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) {
        runtimeListeners.add(listener)
    }

    fun removeRuntimeListener(listener: (stoppedAll: Boolean) -> Unit) {
        runtimeListeners.remove(listener)
    }

    fun notifyRuntimeEvent(stoppedAll: Boolean) {
        for (l in runtimeListeners) {
            runCatching { l(stoppedAll) }
        }
    }

    fun onDeviceShutdown() {
        if (!initialized) return
        runCatching { daemon.shutdownDaemon() }
        runCatching { dnsServer.stop() }
        runCatching { vpnProxy.stop() }
        runCatching { netRelay.stop() }
    }
}
