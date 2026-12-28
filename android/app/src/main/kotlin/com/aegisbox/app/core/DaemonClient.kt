package com.aegisbox.app.core

import android.content.Context
import android.os.Process
import com.aegisbox.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class DaemonExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

data class LiveInstanceStatus(
    val id: Int,
    val name: String,
    val state: String,
    val laneAUid: Int,
    val securityTier: String,
    val leaderPid: Int?,
    val taskCount: Int,
    val memoryBytes: Long,
    val overlayActive: Boolean = false,
    val presenterPid: Int? = null,
    val xloriePid: Int? = null,
    val gpuModeActive: String = "auto",
    val virglPid: Int? = null,
    val powerProfile: String = "balanced",
    val pidNsActive: Boolean = false,
    val isOci: Boolean = false,
    val ociNetworkMode: String? = null,
    val ociUidBase: Int? = null,
    val ociExitCode: Int? = null,
    val ociRestartCount: Int = 0,
    val ociCrashLoop: Boolean = false,
    val ociPodId: String? = null,
    val ociServiceName: String? = null,
    val ociTunActive: Boolean = false,
    val ociHealthStatus: String? = null, // "starting" | "healthy" | "unhealthy"
    val ociHealthFailingStreak: Int = 0,
    val ociCtlEnabled: Boolean = false,
)

data class LivePodStatus(
    val podId: String,
    val name: String,
    val holderPid: Int,
    val memberIds: List<Int>,
    val serviceHosts: List<String>,
    val tunActive: Boolean,
)

class PtySession(
    private val socket: UnixClientSocket,
    private val server: UnixServerSocket,
    private val sockFile: File,
) {
    private val closed = AtomicBoolean(false)

    fun sendInput(data: ByteArray) {
        if (closed.get()) return
        val frame = ByteBuffer.allocate(5 + data.size)
            .put(0x01.toByte())
            .putInt(data.size)
            .put(data)
            .array()
        synchronized(socket) {
            runCatching { socket.outputStream.write(frame) }
        }
    }

    fun resize(cols: Int, rows: Int) {
        if (closed.get()) return
        val frame = ByteBuffer.allocate(5)
            .put(0x02.toByte())
            .putShort(cols.coerceIn(10, 500).toShort())
            .putShort(rows.coerceIn(4, 200).toShort())
            .array()
        synchronized(socket) {
            runCatching { socket.outputStream.write(frame) }
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
            runCatching { server.close() }
            runCatching { sockFile.delete() }
        }
    }
}

/**
 * SELinux-Enforcing Zero-AVC Reverse-Connect Control Server.
 * The unprivileged App listens on `/data/user/0/<pkg>/cache/run/ctrl.sock` (filesystem-path AF_UNIX)
 * and launches `nativeLibraryDir/libaegisd.so` on-demand via standard `su`.
 * `aegisd` connects inward, both sides verify SO_PEERCRED & 256-bit Keystore token.
 */
class DaemonClient(
    private val context: Context,
    private val vault: VaultManager,
    private val tokenManager: KeystoreTokenManager,
) {
    private val executor = Executors.newCachedThreadPool()
    private val ptySeq = AtomicInteger(1)
    private val backupSeq = AtomicInteger(1)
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
            // Retry su launch if user tapped Connect Daemon again after granting KernelSU Root!
            executor.execute {
                val token = tokenManager.getOrCreateToken()
                val sockPath = vault.controlSocketPath()
                val liveDnsPort = AegisRuntimeHolder.dnsServer.boundPort.takeIf { it > 0 } ?: dnsPort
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

                // Launch aegisd via standard `su` (cross-branch compatible: KernelSU, KernelSU-Next, SukiSU)
                val suError = launchDaemonViaSu(sockPath, token, dnsPort)
                val debugTokenFile = File(vault.runRoot, ".avd_session_token")
                if (suError != null) {
                    if (BuildConfig.DEBUG) {
                        // AOSP userdebug AVDs restrict /system/xbin/su to root:shell (04750).
                        // Keep ctrl.sock open so ADB-simulated KernelSU launch can connect inward
                        // and exercise the exact same SELinux Enforcing untrusted_app <-> su IPC!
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

                // Accept loop (also cleanly re-accepts if aegisd reconnects after App restart!)
                while (serverSocket != null && loopGen.get() == myGen) {
                    val client = try {
                        srv.accept(expectedPeerUid = 0)
                    } catch (e: IOException) {
                        if (serverSocket == null || loopGen.get() != myGen) break
                        Thread.sleep(300)
                        continue
                    }

                    val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
                    val writer = OutputStreamWriter(client.outputStream, Charsets.UTF_8)

                    // Verify daemon's Auth token first using constant-time comparison
                    val firstLine = reader.readLine()
                    val firstJson = firstLine?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val peerToken = firstJson?.optString("token", "") ?: ""
                    val tokenMatches = MessageDigest.isEqual(
                        peerToken.toByteArray(Charsets.UTF_8),
                        token.toByteArray(Charsets.UTF_8),
                    )
                    if (firstJson?.optString("op") != "auth" || !tokenMatches) {
                        runCatching { client.close() }
                        continue
                    }

                    // Send App's mutual Auth confirmation
                    val authCmd = JSONObject().put("op", "auth").put("token", token).toString()
                    writer.write("$authCmd\n")
                    writer.flush()
                    val ackLine = reader.readLine()
                    val ackJson = ackLine?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (ackJson?.optString("status") != "ok") {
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

                    // Always sync LIVE DNS boundPort, App `0700` reverse AF_UNIX net_relay.sock, and
                    // fresh App-UID VPN proxy port/password immediately upon reconnect!
                    val liveDnsPort = AegisRuntimeHolder.dnsServer.boundPort.takeIf { it > 0 } ?: dnsPort
                    if (liveDnsPort > 0) {
                        runCatching { sendRpc(JSONObject().put("op", "update_dns_port").put("port", liveDnsPort)) }
                    }
                    runCatching {
                        val (relaySock, relayTok) = AegisRuntimeHolder.netRelay.start()
                        updateNetRelay(relaySock, relayTok)
                    }
                    runCatching {
                        val proxy = AegisRuntimeHolder.vpnProxy
                        val vpnUp = proxy.isAndroidVpnActive()
                        // Android 15+ (SDK >= 35) netd BACKGROUND_MATCH blocks non-lo egress for desktop UID 60000+
                        val desktopLoopbackProxy = vpnUp || android.os.Build.VERSION.SDK_INT >= 35
                        val liveInstances = listInstances()
                        val needAlwaysProxy = desktopLoopbackProxy || liveInstances.any {
                            it.isOci && it.ociNetworkMode == "isolated_net_ns"
                        }
                        if (needAlwaysProxy && proxy.boundPort <= 0) {
                            proxy.start()
                        }
                        val proxyUrl = proxy.httpProxyUrl().takeIf { it.isNotBlank() }
                        for (inst in liveInstances) {
                            val urlForInst = when {
                                inst.isOci && inst.ociNetworkMode == "isolated_net_ns" -> proxyUrl
                                desktopLoopbackProxy -> proxyUrl
                                else -> null
                            }
                            runCatching { updateProxyUrl(inst.id, urlForInst) }
                        }
                    }

                    statusListener?.invoke(true, "Connected to aegisd (mutual auth + SO_PEERCRED verified)")

                    // Wait until this connection drops before accepting next reconnect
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

        // Try standard KernelSU / Magisk / Android `su` paths in order (never hardcode private ioctls)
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
    fun sendRpc(request: JSONObject): JSONObject {
        synchronized(rpcLock) {
            val w = activeWriter ?: throw IOException("aegisd not connected")
            val r = activeReader ?: throw IOException("aegisd not connected")
            try {
                w.write("${request}\n")
                w.flush()
                val respLine = r.readLine() ?: throw IOException("aegisd closed connection")
                return JSONObject(respLine)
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

    fun probe(): JSONObject {
        val resp = sendRpc(JSONObject().put("op", "probe"))
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "probe failed"))
        }
        return resp.getJSONObject("probe")
    }

    fun listInstances(): List<LiveInstanceStatus> {
        val resp = sendRpc(JSONObject().put("op", "list_instances"))
        if (resp.optString("status") != "ok") return emptyList()
        val arr = resp.optJSONArray("instances") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            LiveInstanceStatus(
                id = o.getInt("id"),
                name = o.getString("name"),
                state = o.getString("state"),
                laneAUid = o.getInt("lane_a_uid"),
                securityTier = o.getString("security_tier"),
                leaderPid = if (o.isNull("leader_pid")) null else o.getInt("leader_pid"),
                taskCount = o.getInt("task_count"),
                memoryBytes = o.getLong("memory_bytes"),
                overlayActive = o.optBoolean("overlay_active", false),
                presenterPid = if (o.isNull("presenter_pid")) null else o.optInt("presenter_pid"),
                xloriePid = if (o.isNull("xlorie_pid")) null else o.optInt("xlorie_pid"),
                gpuModeActive = o.optString("gpu_mode_active", "auto"),
                virglPid = if (o.isNull("virgl_pid")) null else o.optInt("virgl_pid"),
                powerProfile = o.optString("power_profile", "balanced"),
                pidNsActive = o.optBoolean("pid_ns_active", false),
                isOci = o.optBoolean("is_oci", false),
                ociNetworkMode = if (o.isNull("oci_network_mode")) null else o.optString("oci_network_mode"),
                ociUidBase = if (o.isNull("oci_uid_base")) null else o.optInt("oci_uid_base"),
                ociExitCode = if (o.isNull("oci_exit_code")) null else o.optInt("oci_exit_code"),
                ociRestartCount = o.optInt("oci_restart_count", 0),
                ociCrashLoop = o.optBoolean("oci_crash_loop", false),
                ociPodId = if (o.isNull("oci_pod_id")) null else o.optString("oci_pod_id").takeIf { it.isNotBlank() },
                ociServiceName = if (o.isNull("oci_service_name")) null else o.optString("oci_service_name").takeIf { it.isNotBlank() },
                ociTunActive = o.optBoolean("oci_tun_active", false),
                ociHealthStatus = if (o.isNull("oci_health_status")) null else o.optString("oci_health_status").takeIf { it.isNotBlank() },
                ociHealthFailingStreak = o.optInt("oci_health_failing_streak", 0),
                ociCtlEnabled = o.optBoolean("oci_ctl_enabled", false),
            )
        }
    }

    fun updateNetRelay(sockPath: String?, token: String?) {
        val req = JSONObject().put("op", "update_net_relay")
        if (!sockPath.isNullOrBlank() && !token.isNullOrBlank()) {
            req.put("sock_path", sockPath).put("token", token)
        }
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "update_net_relay failed"))
        }
    }

    fun createPod(
        podId: String,
        name: String,
        dnsPort: Int,
        proxyUrl: String?,
        netRelaySockPath: String?,
        netRelayToken: String?,
    ): LivePodStatus {
        val req = JSONObject()
            .put("op", "create_pod")
            .put("pod_id", podId)
            .put("name", name)
            .put("app_dns_port", dnsPort)
        if (!proxyUrl.isNullOrBlank()) req.put("proxy_url", proxyUrl)
        if (!netRelaySockPath.isNullOrBlank() && !netRelayToken.isNullOrBlank()) {
            req.put("net_relay_sock_path", netRelaySockPath)
            req.put("net_relay_token", netRelayToken)
        }
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "create_pod failed"))
        }
        val arr = resp.optJSONArray("pods")
        if (arr != null && arr.length() > 0) {
            return parsePodSummary(arr.getJSONObject(0))
        }
        return LivePodStatus(podId, name, 0, emptyList(), emptyList(), false)
    }

    fun stopPod(podId: String) {
        val resp = sendRpc(JSONObject().put("op", "stop_pod").put("pod_id", podId))
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "stop_pod failed"))
        }
    }

    fun listPods(): List<LivePodStatus> {
        val resp = sendRpc(JSONObject().put("op", "list_pods"))
        if (resp.optString("status") != "ok") return emptyList()
        val arr = resp.optJSONArray("pods") ?: JSONArray()
        return (0 until arr.length()).map { i -> parsePodSummary(arr.getJSONObject(i)) }
    }

    private fun parsePodSummary(o: JSONObject): LivePodStatus {
        val mArr = o.optJSONArray("member_ids") ?: JSONArray()
        val hArr = o.optJSONArray("service_hosts") ?: JSONArray()
        return LivePodStatus(
            podId = o.getString("pod_id"),
            name = o.optString("name", o.getString("pod_id")),
            holderPid = o.optInt("holder_pid", 0),
            memberIds = (0 until mArr.length()).map { mArr.getInt(it) },
            serviceHosts = (0 until hArr.length()).map { hArr.optString(it, "") }.filter { it.isNotEmpty() },
            tunActive = o.optBoolean("tun_active", false),
        )
    }

    fun formatExt4(imagePath: String, label: String) {
        val resp = sendRpc(
            JSONObject()
                .put("op", "format_ext4")
                .put("image_path", imagePath)
                .put("label", label)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "format_ext4 failed"))
        }
    }

    fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String = "aegis") {
        val resp = sendRpc(
            JSONObject()
                .put("op", "extract_rootfs")
                .put("image_path", imagePath)
                .put("tar_path", tarPath)
                .put("inst_id", instId)
                .put("username", username)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "extract_rootfs failed"))
        }
    }

    fun applyOciLayers(
        imagePath: String,
        layers: List<Pair<String, String>>,
        instId: Int,
        ociUidBase: Int,
    ) {
        val arr = JSONArray()
        for ((digest, blobPath) in layers) {
            arr.put(JSONObject().put("digest", digest).put("blob_path", blobPath))
        }
        val resp = sendRpc(
            JSONObject()
                .put("op", "apply_oci_layers")
                .put("image_path", imagePath)
                .put("layers", arr)
                .put("inst_id", instId)
                .put("oci_uid_base", ociUidBase)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "apply_oci_layers failed"))
        }
    }

    fun formatVolume(volumeName: String, volumeImagePath: String) {
        val resp = sendRpc(
            JSONObject()
                .put("op", "format_volume")
                .put("volume_name", volumeName)
                .put("volume_image_path", volumeImagePath)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "format_volume failed"))
        }
    }

    fun startOciContainer(
        cfg: OciContainerConfig,
        dnsPort: Int,
        proxyUrl: String?,
        vaultMgr: VaultManager,
        resolvedEnv: List<String> = cfg.env,
        netRelaySockPath: String? = null,
        netRelayToken: String? = null,
    ) {
        val portsArr = JSONArray()
        for (p in cfg.ports) {
            portsArr.put(
                JSONObject()
                    .put("host_port", p.hostPort)
                    .put("container_port", p.containerPort)
                    .put("protocol", p.protocol)
                    .put("bind_lan", p.bindLan)
            )
        }
        val volsArr = JSONArray()
        for (v in cfg.volumes) {
            volsArr.put(
                JSONObject()
                    .put("volume_name", v.volumeName)
                    .put("volume_image_path", vaultMgr.volumeImageFile(v.volumeName).absolutePath)
                    .put("target_path", v.targetPath)
                    .put("read_only", v.readOnly)
            )
        }
        val ociObj = JSONObject()
            .put("entrypoint", JSONArray(cfg.entrypoint))
            .put("cmd", JSONArray(cfg.cmd))
            .put("env", JSONArray(resolvedEnv))
            .put("working_dir", cfg.workingDir)
            .put("user", cfg.user)
            .put("network_mode", cfg.networkMode)
            .put("ports", portsArr)
            .put("volumes", volsArr)
            .put("oci_uid_base", cfg.ociUidBase)
            .put("restart_policy", cfg.restartPolicy)
        if (!cfg.podId.isNullOrBlank()) {
            ociObj.put("pod_id", cfg.podId)
        }
        if (!cfg.serviceName.isNullOrBlank()) {
            ociObj.put("service_name", cfg.serviceName)
        }
        cfg.healthcheck?.let { hc ->
            val hcObj = JSONObject()
                .put("test_cmd", JSONArray(hc.testCmd))
                .put("interval_secs", hc.intervalSecs)
                .put("timeout_secs", hc.timeoutSecs)
                .put("start_period_secs", hc.startPeriodSecs)
                .put("retries", hc.retries)
            if (hc.tcpPort != null) hcObj.put("tcp_port", hc.tcpPort)
            ociObj.put("healthcheck", hcObj)
        }

        val req = JSONObject()
            .put("op", "start_instance")
            .put("id", cfg.id)
            .put("name", cfg.name)
            .put("image_path", cfg.imagePath)
            .put("host_socket_dir", cfg.hostSocketDir)
            .put("gpu_mode", "track3_software")
            .put("sudo_policy", "disabled")
            .put("power_profile", cfg.powerProfile)
            .put("app_dns_port", dnsPort)
            .put("helper_bin_dir", context.applicationInfo.nativeLibraryDir)
            .put("oci", ociObj)
        if (cfg.memoryLimitMb > 0) {
            req.put("memory_limit_mb", cfg.memoryLimitMb)
        }
        if (!proxyUrl.isNullOrBlank()) {
            req.put("proxy_url", proxyUrl)
        }
        if (!netRelaySockPath.isNullOrBlank() && !netRelayToken.isNullOrBlank()) {
            req.put("net_relay_sock_path", netRelaySockPath)
            req.put("net_relay_token", netRelayToken)
        }
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "start_instance (OCI) failed"))
        }
    }

    fun startInstance(
        cfg: InstanceConfig,
        dnsPort: Int,
        audioToken: String? = null,
        driverOverlayDir: String? = null,
        sudoToken: String? = null,
        proxyUrl: String? = null,
        ociCtlToken: String? = null,
    ) {
        val req = JSONObject()
            .put("op", "start_instance")
            .put("id", cfg.id)
            .put("name", cfg.name)
            .put("image_path", cfg.imagePath)
            .put("host_socket_dir", cfg.hostSocketDir)
            .put("gpu_mode", cfg.gpuMode)
            .put("sudo_policy", cfg.sudoPolicy)
            .put("power_profile", cfg.powerProfile)
            .put("enable_oci_ctl", cfg.enableOciCtl && !ociCtlToken.isNullOrBlank())
            .put("app_dns_port", dnsPort)
            .put("helper_bin_dir", context.applicationInfo.nativeLibraryDir)
        if (cfg.hasCheckpoint) {
            req.put("overlay_delta_path", cfg.deltaImagePath)
        }
        if (!driverOverlayDir.isNullOrBlank()) {
            req.put("driver_overlay_dir", driverOverlayDir)
        }
        if (!audioToken.isNullOrBlank()) {
            req.put("audio_token", audioToken)
        }
        if (!sudoToken.isNullOrBlank()) {
            req.put("sudo_token", sudoToken)
        }
        if (!proxyUrl.isNullOrBlank()) {
            req.put("proxy_url", proxyUrl)
        }
        if (cfg.enableOciCtl && !ociCtlToken.isNullOrBlank()) {
            req.put("oci_ctl_token", ociCtlToken)
        }
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "start_instance failed"))
        }
    }

    fun updateProxyUrl(id: Int, proxyUrl: String?) {
        val req = JSONObject()
            .put("op", "update_proxy_url")
            .put("id", id)
        if (!proxyUrl.isNullOrBlank()) {
            req.put("proxy_url", proxyUrl)
        } else {
            req.put("proxy_url", JSONObject.NULL)
        }
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "update_proxy_url failed"))
        }
    }

    fun setPowerProfile(id: Int, profile: String) {
        val resp = sendRpc(
            JSONObject()
                .put("op", "set_power_profile")
                .put("id", id)
                .put("profile", profile)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "set_power_profile failed"))
        }
    }

    /**
     * Stream a stopped instance's sparse ext4 `rootfs.img` directly from `aegisd` into an Android SAF
     * `OutputStream` as a `.abox` (`tar.zst` + `AGSP` sparse extents + SHA-256) with ZERO `/data` temp file!
     */
    fun exportBackupToStream(
        cfg: InstanceConfig,
        output: OutputStream,
        onBytes: (Long) -> Unit = {},
    ): JSONObject {
        val sockPath = vault.newBackupSocketPath(backupSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val pumpFuture = executor.submit<Long> {
            val client = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(client)
            try {
                client.use { c ->
                    val peerTok = ByteArray(64)
                    c.readExact(peerTok)
                    if (!MessageDigest.isEqual(peerTok, tokenBytes)) {
                        throw IOException("backup export mutual token mismatch")
                    }
                    c.outputStream.write(tokenBytes)
                    val buf = ByteArray(65536)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = c.inputStream.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 350L) {
                            lastReport = now
                            onBytes(total)
                        }
                    }
                    output.flush()
                    onBytes(total)
                    total
                }
            } finally {
                activeClientRef.set(null)
            }
        }
        try {
            val req = JSONObject()
                .put("op", "export_backup")
                .put("id", cfg.id)
                .put("image_path", cfg.imagePath)
                .put("backup_sock_path", sockPath)
                .put("token", token)
                .put("name", cfg.name)
                .put("distro", cfg.distro)
                .put("size_gb", cfg.sizeGb)
                .put("gpu_mode", cfg.gpuMode)
                .put("sudo_policy", cfg.sudoPolicy)
            val resp = sendRpc(req)
            if (resp.optString("status") != "ok") {
                pumpFuture.cancel(true)
                runCatching { activeClientRef.getAndSet(null)?.close() }
                throw IOException(resp.optString("message", "export_backup failed"))
            }
            pumpFuture.get(30, TimeUnit.SECONDS)
            return resp.getJSONObject("backup_manifest")
        } finally {
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
        }
    }

    /**
     * Stream-restore a `.abox` archive directly from an Android SAF `InputStream` into an App-preallocated
     * sparse `rootfs.img` (preserving App UID + `app_data_file` MCS label & F2FS holes).
     */
    fun importBackupFromStream(
        imagePath: String,
        input: InputStream,
        onBytes: (Long) -> Unit = {},
    ): JSONObject {
        val sockPath = vault.newBackupSocketPath(backupSeq.getAndIncrement())
        val token = vault.newSessionToken64()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val activeClientRef = AtomicReference<UnixClientSocket?>(null)
        val pumpFuture = executor.submit<Long> {
            val client = srv.accept(expectedPeerUid = 0)
            activeClientRef.set(client)
            try {
                client.use { c ->
                    val peerTok = ByteArray(64)
                    c.readExact(peerTok)
                    if (!MessageDigest.isEqual(peerTok, tokenBytes)) {
                        throw IOException("backup import mutual token mismatch")
                    }
                    c.outputStream.write(tokenBytes)
                    val buf = ByteArray(65536)
                    var total = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        c.outputStream.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 350L) {
                            lastReport = now
                            onBytes(total)
                        }
                    }
                    onBytes(total)
                    total
                }
            } finally {
                activeClientRef.set(null)
            }
        }
        try {
            val req = JSONObject()
                .put("op", "import_backup")
                .put("image_path", imagePath)
                .put("backup_sock_path", sockPath)
                .put("token", token)
            val resp = sendRpc(req)
            if (resp.optString("status") != "ok") {
                pumpFuture.cancel(true)
                runCatching { activeClientRef.getAndSet(null)?.close() }
                throw IOException(resp.optString("message", "import_backup failed"))
            }
            // Do NOT swallow pumpFuture exceptions: aegisd drains zstd to EOF cleanly so any error here is real!
            pumpFuture.get(30, TimeUnit.SECONDS)
            return resp.getJSONObject("backup_manifest")
        } finally {
            runCatching { activeClientRef.getAndSet(null)?.close() }
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
        }
    }

    fun createCheckpoint(deltaPath: String, label: String) {
        val resp = sendRpc(
            JSONObject()
                .put("op", "create_checkpoint")
                .put("delta_path", deltaPath)
                .put("label", label)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "create_checkpoint failed"))
        }
    }

    fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {
        val resp = sendRpc(
            JSONObject()
                .put("op", "commit_checkpoint")
                .put("id", id)
                .put("image_path", imagePath)
                .put("delta_path", deltaPath)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "commit_checkpoint failed"))
        }
    }

    fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String {
        val resp = sendRpc(
            JSONObject()
                .put("op", "copy_exchange_file")
                .put("id", id)
                .put("host_src_path", hostSrcPath)
                .put("guest_filename", guestFilename)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "copy_exchange_file failed"))
        }
        return resp.optString("message", "copied")
    }

    fun launchPresenter(
        id: Int,
        displaySockPath: String,
        width: Int,
        height: Int,
        token: String,
        testPattern: Boolean = false,
        refreshHz: Int = 60,
    ): String {
        val presenterBin = File(context.applicationInfo.nativeLibraryDir, "libaegis_presenter.so").absolutePath
        val resp = sendRpc(
            JSONObject()
                .put("op", "launch_presenter")
                .put("id", id)
                .put("display_sock_path", displaySockPath)
                .put("presenter_bin", presenterBin)
                .put("width", width)
                .put("height", height)
                .put("token", token)
                .put("test_pattern", testPattern)
                .put("refresh_hz", refreshHz)
        )
        if (resp.optString("status") != "ok") {
            throw IOException(resp.optString("message", "launch_presenter failed"))
        }
        return resp.optString("message", "presenter started")
    }

    fun stopPresenter(id: Int) {
        runCatching { sendRpc(JSONObject().put("op", "stop_presenter").put("id", id)) }
    }

    fun stopInstance(id: Int) {
        val resp = sendRpc(JSONObject().put("op", "stop_instance").put("id", id))
        if (resp.optString("status") != "ok") throw IOException(resp.optString("message"))
    }

    fun freezeInstance(id: Int) {
        val resp = sendRpc(JSONObject().put("op", "freeze_instance").put("id", id))
        if (resp.optString("status") != "ok") throw IOException(resp.optString("message"))
    }

    fun thawInstance(id: Int) {
        val resp = sendRpc(JSONObject().put("op", "thaw_instance").put("id", id))
        if (resp.optString("status") != "ok") throw IOException(resp.optString("message"))
    }

    fun trimInstance(id: Int): String {
        val resp = sendRpc(JSONObject().put("op", "trim_instance").put("id", id))
        if (resp.optString("status") != "ok") throw IOException(resp.optString("message"))
        return resp.optString("message", "trimmed")
    }

    fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String = "/"): DaemonExecResult {
        val req = JSONObject()
            .put("op", "exec_command")
            .put("id", id)
            .put("lane_b", laneB)
            .put("argv", JSONArray(argv))
            .put("cwd", cwd)
        val resp = sendRpc(req)
        if (resp.optString("status") != "ok") throw IOException(resp.optString("message"))
        val ex = resp.getJSONObject("exec")
        return DaemonExecResult(
            exitCode = ex.getInt("exit_code"),
            stdout = ex.getString("stdout"),
            stderr = ex.getString("stderr"),
        )
    }

    fun openPty(
        id: Int,
        cols: Int,
        rows: Int,
        onOutput: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): PtySession {
        val sockPath = vault.newPtySocketPath(ptySeq.getAndIncrement())
        val srv = UnixServerSocket(sockPath, 0b110_000_000 /* 0600 */)
        val acceptFuture = executor.submit<UnixClientSocket> {
            srv.accept(expectedPeerUid = 0)
        }

        val client = try {
            val req = JSONObject()
                .put("op", "open_pty")
                .put("id", id)
                .put("pty_socket_path", sockPath)
                .put("cols", cols)
                .put("rows", rows)
                .put("shell", "/bin/sh")
            val resp = sendRpc(req)
            if (resp.optString("status") != "ok") {
                throw IOException(resp.optString("message", "open_pty failed"))
            }
            acceptFuture.get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            acceptFuture.cancel(true)
            runCatching { srv.close() }
            runCatching { File(sockPath).delete() }
            throw if (e is IOException) e else IOException("open_pty accept timeout/error: ${e.message}", e)
        }
        val session = PtySession(client, srv, File(sockPath))

        executor.execute {
            val hdr = ByteArray(1)
            val four = ByteArray(4)
            try {
                while (true) {
                    client.readExact(hdr)
                    when (hdr[0].toInt() and 0xFF) {
                        0x01 -> {
                            client.readExact(four)
                            val len = ByteBuffer.wrap(four).int
                            if (len <= 0 || len > 1024 * 1024) break
                            val data = ByteArray(len)
                            client.readExact(data)
                            onOutput(String(data, Charsets.UTF_8))
                        }
                        0x03 -> {
                            client.readExact(four)
                            val code = ByteBuffer.wrap(four).int
                            onExit(code)
                            break
                        }
                        else -> break
                    }
                }
            } catch (_: Exception) {
                onExit(-1)
            } finally {
                session.close()
            }
        }
        return session
    }

    fun shutdownDaemon() {
        runCatching { sendRpc(JSONObject().put("op", "shutdown_daemon")) }
        closeLocalServer()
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
