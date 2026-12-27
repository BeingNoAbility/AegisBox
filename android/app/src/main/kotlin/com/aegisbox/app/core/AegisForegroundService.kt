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

/**
 * Holds AegisBox's local DnsResolver bridge and displays a transparent notification capsule
 * when containers are active. Never mutates Android global settings or device_config.
 */
class AegisForegroundService : Service() {
    companion object {
        private const val CHANNEL_ID = "aegisbox_runtime"
        private const val NOTIF_ID = 1001
        const val ACTION_UPDATE_STATUS = "com.aegisbox.app.UPDATE_STATUS"
        const val EXTRA_STATUS_TEXT = "status_text"

        fun start(context: Context, statusText: String = "AegisBox runtime active") {
            val intent = Intent(context, AegisForegroundService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AegisForegroundService::class.java))
        }
    }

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AegisRuntimeHolder.init(applicationContext)
        if (intent == null) {
            // Self-recovery after Android START_STICKY process restart (keeps DNS, VPN proxy & daemon IPC alive!)
            val port = AegisRuntimeHolder.dnsServer.start()
            runCatching { AegisRuntimeHolder.vpnProxy.start() }
            if (!AegisRuntimeHolder.daemon.isConnected) {
                AegisRuntimeHolder.daemon.startServerAndConnect(port, null)
            }
        }
        val text = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "AegisBox daemon & DNS bridge ready"
        val notif = buildNotification(text)
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(shutdownReceiver) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AegisBox Linux Host",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows running AegisBox container status and local DNS bridge"
        }
        nm.createNotificationChannel(channel)
    }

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
            .build()
    }
}

/**
 * Process-wide singleton holding VaultManager, AegisDnsServer, and DaemonClient across configuration changes.
 */
object AegisRuntimeHolder {
    @Volatile
    private var initialized = false

    lateinit var vault: VaultManager
        private set
    lateinit var tokenManager: KeystoreTokenManager
        private set
    lateinit var dnsServer: AegisDnsServer
        private set
    lateinit var vpnProxy: AegisVpnProxy
        private set
    lateinit var daemon: DaemonClient
        private set

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext
        vault = VaultManager(appCtx)
        tokenManager = KeystoreTokenManager(appCtx)
        dnsServer = AegisDnsServer(appCtx)
        vpnProxy = AegisVpnProxy(appCtx)
        daemon = DaemonClient(appCtx, vault, tokenManager)
        initialized = true
    }

    fun onDeviceShutdown() {
        if (!initialized) return
        runCatching { daemon.shutdownDaemon() }
        runCatching { dnsServer.stop() }
        runCatching { vpnProxy.stop() }
    }
}
