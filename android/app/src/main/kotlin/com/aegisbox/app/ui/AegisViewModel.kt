package com.aegisbox.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aegisbox.app.core.AegisForegroundService
import com.aegisbox.app.core.AegisRuntimeHolder
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus
import com.aegisbox.app.core.PtySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

data class AegisUiState(
    val selectedTab: Int = 0,
    val daemonConnected: Boolean = false,
    val statusBanner: String = "Tap Connect to launch aegisd via KernelSU su",
    val busy: Boolean = false,
    val dnsPort: Int = 0,
    val probeJson: JSONObject? = null,
    val configs: List<InstanceConfig> = emptyList(),
    val liveStatuses: Map<Int, LiveInstanceStatus> = emptyMap(),
    val activePtyInstanceId: Int? = null,
    val terminalLog: String = "AegisBox PTY Terminal — start an instance and press Terminal to attach.\n",
    val selfTestLog: String = "",
)

class AegisViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(AegisUiState())
    val state: StateFlow<AegisUiState> = _state.asStateFlow()

    private var activePty: PtySession? = null
    private val ansiRegex = Regex("\u001B\\[[;?0-9]*[a-zA-Z]")

    init {
        AegisRuntimeHolder.init(application)
        refreshConfigs()
    }

    fun selectTab(tab: Int) {
        _state.update { it.copy(selectedTab = tab) }
    }

    fun refreshConfigs() {
        val cfgs = AegisRuntimeHolder.vault.listConfigs()
        _state.update { it.copy(configs = cfgs) }
    }

    fun connectDaemon() {
        val ctx = getApplication<Application>()
        _state.update { it.copy(busy = true, statusBanner = "Starting local DNS bridge & aegisd via su...") }
        viewModelScope.launch(Dispatchers.IO) {
            val port = AegisRuntimeHolder.dnsServer.start()
            _state.update { it.copy(dnsPort = port) }
            runCatching { AegisForegroundService.start(ctx, "DNS :$port · Connecting aegisd...") }

            AegisRuntimeHolder.daemon.startServerAndConnect(port) { connected, msg ->
                _state.update {
                    it.copy(
                        daemonConnected = connected,
                        busy = false,
                        statusBanner = msg
                    )
                }
                if (connected) {
                    refreshDaemonState()
                }
            }
        }
    }

    fun refreshDaemonState() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val probe = AegisRuntimeHolder.daemon.probe()
                val live = AegisRuntimeHolder.daemon.listInstances().associateBy { it.id }
                val cfgs = AegisRuntimeHolder.vault.listConfigs()
                val runningCount = live.values.count { it.state == "Running" }
                runCatching {
                    AegisForegroundService.start(
                        getApplication(),
                        "Tier ${probe.optString("security_tier")} · $runningCount running · DNS :${AegisRuntimeHolder.dnsServer.boundPort}"
                    )
                }
                _state.update {
                    it.copy(
                        daemonConnected = true,
                        probeJson = probe,
                        configs = cfgs,
                        liveStatuses = live,
                        busy = false
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(busy = false, statusBanner = "Refresh error: ${err.message}") }
            }
        }
    }

    fun quickDeployAlpine(name: String = "alpine-host", sizeGb: Int = 4) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Allocating sparse ext4 image in private vault...") }
            try {
                val tar = AegisRuntimeHolder.vault.ensureAlpineMiniRootfs { progress ->
                    _state.update { it.copy(statusBanner = progress) }
                }
                val cfg = AegisRuntimeHolder.vault.allocateSparseInstance(name, "Alpine Linux 3.21", sizeGb)
                _state.update { it.copy(statusBanner = "Formatting ext4 -b 4096 (buffered I/O, journaled)...") }
                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                _state.update { it.copy(statusBanner = "Extracting rootfs inside isolated Mount NS...") }
                AegisRuntimeHolder.daemon.extractRootfs(cfg.imagePath, tar.absolutePath, cfg.id, "aegis")
                _state.update { it.copy(statusBanner = "Instance '${cfg.name}' ready! Tap Start.") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Deploy failed: ${e.message}") }
            }
        }
    }

    fun importSafTarball(uri: Uri, name: String = "custom-linux", sizeGb: Int = 8) {
        if (!AegisRuntimeHolder.daemon.isConnected) {
            _state.update { it.copy(statusBanner = "Connect to aegisd first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Importing rootfs tarball via Android SAF...") }
            try {
                val inp = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected SAF URI")
                val tarFile = AegisRuntimeHolder.vault.copySafTarballToCache(inp, "saf_${System.currentTimeMillis()}.tar.gz")
                val cfg = AegisRuntimeHolder.vault.allocateSparseInstance(name, "SAF Custom Rootfs", sizeGb)
                AegisRuntimeHolder.daemon.formatExt4(cfg.imagePath, cfg.name)
                AegisRuntimeHolder.daemon.extractRootfs(cfg.imagePath, tarFile.absolutePath, cfg.id, "aegis")
                tarFile.delete()
                _state.update { it.copy(statusBanner = "Imported '${cfg.name}' via SAF!") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "SAF import failed: ${e.message}") }
            }
        }
    }

    fun startInstance(cfg: InstanceConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Starting '${cfg.name}' in private Mount NS...") }
            try {
                val hasKgsl = _state.value.probeJson?.optBoolean("has_kgsl", false) ?: false
                AegisRuntimeHolder.daemon.startInstance(cfg, AegisRuntimeHolder.dnsServer.boundPort, hasKgsl)
                _state.update { it.copy(statusBanner = "Instance '${cfg.name}' running (UID ${60000 + cfg.id})") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Start failed: ${e.message}") }
            }
        }
    }

    fun stopInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(busy = true, statusBanner = "Stopping instance #$id (atomic cgroup.kill)...") }
            if (_state.value.activePtyInstanceId == id) {
                closePty()
            }
            try {
                AegisRuntimeHolder.daemon.stopInstance(id)
                _state.update { it.copy(statusBanner = "Instance #$id stopped cleanly (0 residual tasks)") }
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, statusBanner = "Stop error: ${e.message}") }
            }
        }
    }

    fun toggleFreeze(id: Int, isFrozen: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (isFrozen) AegisRuntimeHolder.daemon.thawInstance(id)
                else AegisRuntimeHolder.daemon.freezeInstance(id)
                refreshDaemonState()
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Freeze/Thaw error: ${e.message}") }
            }
        }
    }

    fun trimInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val msg = AegisRuntimeHolder.daemon.trimInstance(id)
                _state.update { it.copy(statusBanner = "fstrim #$id: $msg") }
            } catch (e: Exception) {
                _state.update { it.copy(statusBanner = "Trim error: ${e.message}") }
            }
        }
    }

    fun deleteInstance(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { AegisRuntimeHolder.daemon.stopInstance(id) }
            AegisRuntimeHolder.vault.deleteInstanceFiles(id)
            refreshDaemonState()
            _state.update { it.copy(statusBanner = "Deleted instance #$id cleanly") }
        }
    }

    fun attachTerminal(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            closePty()
            _state.update {
                it.copy(
                    selectedTab = 1,
                    activePtyInstanceId = id,
                    terminalLog = "[AegisBox] Attaching interactive Lane A PTY (instance #$id, UID ${60000 + id})...\n"
                )
            }
            try {
                val session = AegisRuntimeHolder.daemon.openPty(
                    id = id,
                    cols = 80,
                    rows = 24,
                    onOutput = { chunk ->
                        val cleaned = ansiRegex.replace(chunk, "").replace("\r", "")
                        _state.update { st ->
                            val combined = st.terminalLog + cleaned
                            val capped = if (combined.length > 24000) combined.takeLast(20000) else combined
                            st.copy(terminalLog = capped)
                        }
                    },
                    onExit = { code ->
                        _state.update { st ->
                            st.copy(
                                activePtyInstanceId = null,
                                terminalLog = st.terminalLog + "\n[PTY exited with code $code]\n"
                            )
                        }
                    }
                )
                activePty = session
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        activePtyInstanceId = null,
                        terminalLog = it.terminalLog + "[PTY attach error: ${e.message}]\n"
                    )
                }
            }
        }
    }

    fun sendTerminalBytes(text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            activePty?.sendInput(text.toByteArray(Charsets.UTF_8))
        }
    }

    fun clearTerminal() {
        _state.update { it.copy(terminalLog = "") }
    }

    fun closePty() {
        activePty?.close()
        activePty = null
        _state.update { it.copy(activePtyInstanceId = null) }
    }

    fun runIsolationSelfCheck(instId: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            sb.appendLine("=== AegisBox M1 On-Device Security Self-Check (inst #$instId) ===")
            fun check(title: String, laneB: Boolean, cmd: String) {
                try {
                    val r = AegisRuntimeHolder.daemon.execCommand(instId, laneB, listOf("/bin/sh", "-c", cmd))
                    val out = (r.stdout + r.stderr).trim().take(160)
                    sb.appendLine("[$title] rc=${r.exitCode} | $out")
                } catch (e: Exception) {
                    sb.appendLine("[$title] ERR: ${e.message}")
                }
            }
            check("Lane A UID 60000+", false, "id")
            check("Lane B sudo proxy", false, "sudo id")
            check("DNS 127.0.53.1", false, "cat /etc/resolv.conf")
            check("No /sdcard visible", true, "ls /sdcard /data/media 2>&1 || true")
            check("No /dev/block visible", true, "ls /dev/block 2>&1 || true")
            check("mknod block denied", true, "mknod /tmp/t_sda b 8 0 2>&1 || echo BLOCKED")
            check("proc/1/root blocked", true, "ls /proc/1/root 2>&1 || echo BLOCKED")
            check("hidepid App hidden", true, "ls -d /proc/[0-9]* | wc -l")
            check("kill host PID 1 blocked", true, "kill -9 1 2>&1 || echo BLOCKED")
            _state.update { it.copy(selfTestLog = sb.toString()) }
        }
    }

    fun prepareTracelessUninstall(): Intent {
        closePty()
        runCatching { AegisRuntimeHolder.daemon.shutdownDaemon() }
        runCatching { AegisRuntimeHolder.dnsServer.stop() }
        runCatching { AegisForegroundService.stop(getApplication()) }
        runCatching { AegisRuntimeHolder.vault.wipeAllVaultData() }
        val pkg = getApplication<Application>().packageName
        return Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    override fun onCleared() {
        closePty()
        super.onCleared()
    }
}
