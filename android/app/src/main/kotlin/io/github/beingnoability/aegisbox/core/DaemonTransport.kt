package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.os.Process
import io.github.beingnoability.aegisbox.BuildConfig
import kotlinx.serialization.Serializable
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
private data class PeerAuthHandshake(
    val op: String = "",
    val token: String = "",
)

/**
 * SELinux-Enforcing Zero-AVC Reverse-Connect Unix Socket Transport for `aegisd`.
 * Listens on `<app_cache>/run/ctrl.sock` (mode `0600`), launches `libaegisd.so` on-demand via
 * standard `su`, verifies `SO_PEERCRED == 0` + mutual constant-time 256-bit Keystore token auth,
 * and invokes a single reconnect hook (`onReconnected`) to re-sync DNS/relay/proxy state.
 */
class DaemonTransport(
    private val context: Context,
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
    internal val executor: ExecutorService,
    private val liveDnsPortProvider: () -> Int = { 0 },
    private val onReconnected: (dnsPort: Int) -> Unit = {},
) {
    private val rpcLock = Any()
    private val acceptLoopRunning = AtomicBoolean(false)
    private val loopGen = AtomicLong(0L)

    @Volatile
    private var statusListener: ((Boolean, String) -> Unit)? = null

    @Volatile
    private var serverSocket: UnixServerSocket? = null

    @Volatile
    private var activeClient: UnixClientSocket? = null

    @Volatile
    private var activeReader: BufferedReader? = null

    @Volatile
    private var activeWriter: OutputStreamWriter? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    fun clearStatusListener(expected: ((Boolean, String) -> Unit)? = null) {
        if (expected == null || statusListener === expected) {
            statusListener = null
        }
    }

    fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)? = null) {
        if (onStatusChanged != null) {
            statusListener = onStatusChanged
        }
        if (!acceptLoopRunning.compareAndSet(false, true)) {
            if (isConnected) {
                statusListener?.invoke(true, "Connected to aegisd (mutual auth + SO_PEERCRED verified)")
                return
            }
            executor.execute {
                val token = tokenManager.getOrCreateToken()
                val sockPath = vault.controlSocketPath()
                val liveDnsPort = liveDnsPortProvider().takeIf { it > 0 } ?: dnsPort
                val suError = launchDaemonViaSu(sockPath, token, liveDnsPort)
                if (suError != null && !isConnected) {
                    statusListener?.invoke(false, "Listening on ctrl.sock (waiting for root daemon: $suError)")
                }
            }
            return
        }
        val myGen = loopGen.incrementAndGet()
        executor.execute {
            try {
                val token = tokenManager.getOrCreateToken()
                val sockPath = vault.controlSocketPath()
                val srv = serverSocket ?: UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */).also {
                    serverSocket = it
                }

                val suError = launchDaemonViaSu(sockPath, token, dnsPort)
                val debugTokenFile = File(vault.runRoot, ".avd_session_token")
                if (suError != null) {
                    if (BuildConfig.DEBUG) {
                        debugTokenFile.writeText("$token\n")
                        debugTokenFile.setReadable(false, false)
                        debugTokenFile.setWritable(false, false)
                        debugTokenFile.setReadable(true, true)
                        debugTokenFile.setWritable(true, true)
                    }
                    statusListener?.invoke(false, "Listening on ctrl.sock (waiting for root daemon: $suError)")
                } else {
                    runCatching { debugTokenFile.delete() }
                }

                while (serverSocket != null && loopGen.get() == myGen) {
                    val client = try {
                        srv.accept(expectedPeerUid = 0)
                    } catch (_: IOException) {
                        if (serverSocket == null || loopGen.get() != myGen) break
                        Thread.sleep(300)
                        continue
                    }

                    val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
                    val writer = OutputStreamWriter(client.outputStream, Charsets.UTF_8)

                    val firstLine = reader.readLine()
                    val firstMsg = firstLine?.let {
                        runCatching { DaemonJson.decodeFromString<PeerAuthHandshake>(it) }.getOrNull()
                    }
                    if (firstMsg?.op != "auth" || !TokenDeriver.constantTimeEquals(firstMsg.token, token)) {
                        runCatching { client.close() }
                        continue
                    }

                    val authCmd = DaemonWireBuilder.auth(token)
                    writer.write("$authCmd\n")
                    writer.flush()
                    val ackLine = reader.readLine()
                    val ack = ackLine?.let { runCatching { DaemonWireBuilder.decodeResponse(it) }.getOrNull() }
                    if (ack?.status != "ok") {
                        runCatching { client.close() }
                        continue
                    }

                    runCatching { debugTokenFile.delete() }

                    synchronized(rpcLock) {
                        runCatching { activeClient?.close() }
                        activeClient = client
                        activeReader = reader
                        activeWriter = writer
                        isConnected = true
                    }

                    val liveDnsPort = liveDnsPortProvider().takeIf { it > 0 } ?: dnsPort
                    if (liveDnsPort > 0) {
                        runCatching { sendRpc(DaemonWireBuilder.updateDnsPort(liveDnsPort)) }
                    }
                    runCatching { onReconnected(liveDnsPort) }

                    statusListener?.invoke(true, "Connected to aegisd (mutual auth + SO_PEERCRED verified)")

                    while (isConnected && serverSocket != null && loopGen.get() == myGen) {
                        Thread.sleep(500)
                    }
                }
            } catch (e: Exception) {
                isConnected = false
                if (loopGen.get() == myGen) {
                    statusListener?.invoke(false, "Daemon launch/connect failed: ${e.message}")
                }
            } finally {
                if (loopGen.get() == myGen) {
                    acceptLoopRunning.set(false)
                }
            }
        }
    }

    private fun shellSingleQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    private fun launchDaemonViaSu(ctrlSockPath: String, token: String, dnsPort: Int): String? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val daemonBin = File(nativeDir, "libaegisd.so")
        if (!daemonBin.exists()) {
            return "libaegisd.so missing in $nativeDir"
        }
        val uid = Process.myUid()
        val pkg = context.packageName
        val cmd = listOf(
            shellSingleQuote(daemonBin.absolutePath),
            "--app-uid", uid.toString(),
            "--pkg", shellSingleQuote(pkg),
            "--ctrl-sock", shellSingleQuote(ctrlSockPath),
            "--dns-port", dnsPort.toString(),
            "--token-stdin",
            "--daemonize",
        ).joinToString(" ")

        val suBin = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/debug_ramdisk/su",
            "/sbin/su",
            "/vendor/bin/su",
            "su",
        ).firstOrNull { it == "su" || File(it).exists() } ?: "su"

        return try {
            val pb = ProcessBuilder(suBin, "-c", cmd).redirectErrorStream(true)
            val proc = pb.start()
            proc.outputStream.use { os ->
                os.write("$token\n".toByteArray(Charsets.UTF_8))
                os.flush()
            }
            val exited = proc.waitFor(5, TimeUnit.SECONDS)
            if (!exited) {
                proc.destroy()
                return null
            }
            val code = proc.exitValue()
            if (code == 0) null else "su exited with code $code"
        } catch (e: Exception) {
            e.message ?: "su invocation denied"
        }
    }

    @Throws(IOException::class)
    fun sendRpc(requestJsonLine: String): RpcResponseWire {
        synchronized(rpcLock) {
            val w = activeWriter ?: throw IOException("aegisd not connected")
            val r = activeReader ?: throw IOException("aegisd not connected")
            try {
                w.write("$requestJsonLine\n")
                w.flush()
                val respLine = r.readLine() ?: throw IOException("aegisd closed connection")
                return DaemonWireBuilder.decodeResponse(respLine)
            } catch (e: Exception) {
                isConnected = false
                runCatching { activeClient?.close() }
                activeClient = null
                activeReader = null
                activeWriter = null
                throw IOException("RPC error: ${e.message}", e)
            }
        }
    }

    fun closeLocalServer() {
        isConnected = false
        loopGen.incrementAndGet()
        synchronized(rpcLock) {
            runCatching { activeClient?.close() }
            activeClient = null
            activeReader = null
            activeWriter = null
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptLoopRunning.set(false)
        runCatching { File(vault.runRoot, ".avd_session_token").delete() }
    }
}
