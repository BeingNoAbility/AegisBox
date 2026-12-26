package com.aegisbox.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.core.InstanceConfig
import com.aegisbox.app.core.LiveInstanceStatus

private val BgDark = Color(0xFF0B0F14)
private val CardDark = Color(0xFF131A24)
private val TerminalBg = Color(0xFF06090D)
private val Emerald = Color(0xFF10B981)
private val CyanAccent = Color(0xFF38BDF8)
private val Amber = Color(0xFFF59E0B)
private val Crimson = Color(0xFFEF4444)
private val TextPrimary = Color(0xFFE5EDF5)
private val TextSecondary = Color(0xFF94A3B8)

private val AegisColorScheme = darkColorScheme(
    primary = Emerald,
    secondary = CyanAccent,
    tertiary = Amber,
    error = Crimson,
    background = BgDark,
    surface = CardDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AegisBoxRoot(vm: AegisViewModel) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importSafTarball(uri)
        }
    }

    MaterialTheme(colorScheme = AegisColorScheme) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = BgDark,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                "AegisBox",
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary,
                                fontSize = 19.sp
                            )
                            Text(
                                "Zero-Kernel-Invasion Hardened Linux Host · M1",
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = CardDark),
                    actions = {
                        StatusPill(
                            text = if (state.daemonConnected) "DAEMON ONLINE" else "OFFLINE",
                            color = if (state.daemonConnected) Emerald else Amber
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                )
            },
            bottomBar = {
                NavigationBar(containerColor = CardDark) {
                    NavigationBarItem(
                        selected = state.selectedTab == 0,
                        onClick = { vm.selectTab(0) },
                        icon = { Text("⬡", fontSize = 18.sp) },
                        label = { Text("Instances") }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 1,
                        onClick = { vm.selectTab(1) },
                        icon = { Text(">_", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) },
                        label = { Text("Terminal") }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 2,
                        onClick = { vm.selectTab(2) },
                        icon = { Text("◈", fontSize = 18.sp) },
                        label = { Text("Diagnostics") }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (state.busy) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Emerald,
                        trackColor = CardDark
                    )
                }
                when (state.selectedTab) {
                    0 -> DashboardTab(
                        state = state,
                        onConnect = { vm.connectDaemon() },
                        onRefresh = { vm.refreshDaemonState() },
                        onQuickAlpine = { vm.quickDeployAlpine() },
                        onSafImport = { safPicker.launch(arrayOf("*/*")) },
                        onStart = { vm.startInstance(it) },
                        onStop = { vm.stopInstance(it) },
                        onToggleFreeze = { id, frozen -> vm.toggleFreeze(id, frozen) },
                        onTrim = { vm.trimInstance(it) },
                        onDelete = { vm.deleteInstance(it) },
                        onTerminal = { vm.attachTerminal(it) },
                    )
                    1 -> TerminalTab(
                        state = state,
                        onSend = { vm.sendTerminalBytes(it) },
                        onClear = { vm.clearTerminal() }
                    )
                    else -> DiagnosticsTab(
                        state = state,
                        onRunSelfTest = { id -> vm.runIsolationSelfCheck(id) },
                        onTracelessUninstall = {
                            val delIntent = vm.prepareTracelessUninstall()
                            context.startActivity(delIntent)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun DashboardTab(
    state: AegisUiState,
    onConnect: () -> Unit,
    onRefresh: () -> Unit,
    onQuickAlpine: () -> Unit,
    onSafImport: () -> Unit,
    onStart: (InstanceConfig) -> Unit,
    onStop: (Int) -> Unit,
    onToggleFreeze: (Int, Boolean) -> Unit,
    onTrim: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    onTerminal: (Int) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = state.statusBanner,
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    val probe = state.probeJson
                    if (probe != null) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatusPill(probe.optString("security_tier", "L1"), CyanAccent)
                            StatusPill(
                                if (probe.optBoolean("selinux_enforcing")) "SELinux Enforcing" else "Permissive",
                                if (probe.optBoolean("selinux_enforcing")) Emerald else Crimson
                            )
                            StatusPill("Page ${probe.optLong("page_size", 4096) / 1024}KB", CyanAccent)
                            StatusPill("DNS 127.0.53.1 -> :${state.dnsPort}", Emerald)
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = if (state.daemonConnected) onRefresh else onConnect,
                            colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                        ) {
                            Text(if (state.daemonConnected) "Refresh" else "Connect Daemon", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(onClick = onQuickAlpine, enabled = state.daemonConnected && !state.busy) {
                            Text("Quick Alpine")
                        }
                        OutlinedButton(onClick = onSafImport, enabled = state.daemonConnected && !state.busy) {
                            Text("SAF Import")
                        }
                    }
                }
            }
        }

        if (state.configs.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Column(Modifier.padding(18.dp)) {
                        Text("No Linux instances yet", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Tap 'Connect Daemon' to launch aegisd via KernelSU App Profile, then deploy an Alpine host or import any ARM64/x86_64 rootfs tarball via Android SAF.",
                            color = TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }

        items(state.configs, key = { it.id }) { cfg ->
            InstanceCard(
                cfg = cfg,
                live = state.liveStatuses[cfg.id],
                daemonConnected = state.daemonConnected,
                onStart = { onStart(cfg) },
                onStop = { onStop(cfg.id) },
                onToggleFreeze = { frozen -> onToggleFreeze(cfg.id, frozen) },
                onTrim = { onTrim(cfg.id) },
                onDelete = { onDelete(cfg.id) },
                onTerminal = { onTerminal(cfg.id) },
            )
        }
    }
}

@Composable
private fun InstanceCard(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    daemonConnected: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleFreeze: (Boolean) -> Unit,
    onTrim: () -> Unit,
    onDelete: () -> Unit,
    onTerminal: () -> Unit,
) {
    val running = live != null
    val frozen = live?.state == "Frozen"

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(cfg.name, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TextPrimary)
                    Text(
                        "${cfg.distro} · Sparse ext4 ${cfg.sizeGb}GB · UID ${60000 + cfg.id}",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
                StatusPill(
                    text = live?.state?.uppercase() ?: "STOPPED",
                    color = when {
                        frozen -> Amber
                        running -> Emerald
                        else -> TextSecondary
                    }
                )
            }

            if (live != null) {
                val memMb = live.memoryBytes / (1024 * 1024)
                Text(
                    "Tasks: ${live.taskCount} · RAM: ${memMb} MiB · Tier: ${live.securityTier}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = CyanAccent
                )
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!running) {
                    Button(
                        onClick = onStart,
                        enabled = daemonConnected,
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                    ) {
                        Text("Start", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = onDelete) {
                        Text("Delete", color = Crimson)
                    }
                } else {
                    Button(
                        onClick = onTerminal,
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark)
                    ) {
                        Text("Terminal", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = { onToggleFreeze(frozen) }) {
                        Text(if (frozen) "Thaw" else "Freeze")
                    }
                    OutlinedButton(onClick = onTrim) {
                        Text("fstrim")
                    }
                    OutlinedButton(onClick = onStop) {
                        Text("Stop", color = Crimson)
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalTab(
    state: AegisUiState,
    onSend: (String) -> Unit,
    onClear: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val scroll = rememberScrollState()

    LaunchedEffect(state.terminalLog.length) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (state.activePtyInstanceId != null)
                    "PTY Attached: Instance #${state.activePtyInstanceId} (Lane A UID ${60000 + state.activePtyInstanceId})"
                else "No active PTY session",
                color = CyanAccent,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
            OutlinedButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                Text("Clear", fontSize = 11.sp)
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(TerminalBg, RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                .padding(10.dp)
                .verticalScroll(scroll)
        ) {
            Text(
                text = state.terminalLog,
                color = Color(0xFFD1FAE5),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }

        // Extra-keys bar
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "ESC" to "\u001B",
                "TAB" to "\t",
                "CTRL+C" to "\u0003",
                "id" to "id\n",
                "sudo id" to "sudo id\n",
                "uname -a" to "uname -a\n",
            ).forEach { (label, payload) ->
                OutlinedButton(
                    onClick = { onSend(payload) },
                    enabled = state.activePtyInstanceId != null,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Enter Linux command...", fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
            )
            Button(
                onClick = {
                    onSend(input + "\n")
                    input = ""
                },
                enabled = state.activePtyInstanceId != null,
                colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
            ) {
                Text("Run", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DiagnosticsTab(
    state: AegisUiState,
    onRunSelfTest: (Int) -> Unit,
    onTracelessUninstall: () -> Unit,
) {
    val runningId = state.liveStatuses.keys.firstOrNull()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Red-Line Security Self-Check", fontWeight = FontWeight.Bold, color = TextPrimary)
                Button(
                    onClick = { runningId?.let(onRunSelfTest) },
                    enabled = runningId != null,
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = BgDark)
                ) {
                    Text(if (runningId != null) "Run Self-Check on #$runningId" else "Start an instance first")
                }
                if (state.selfTestLog.isNotBlank()) {
                    Text(
                        text = state.selfTestLog,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFD1FAE5)
                    )
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Live Kernel & Cgroup Probe", fontWeight = FontWeight.Bold, color = TextPrimary)
                val probe = state.probeJson
                if (probe == null) {
                    Text("Connect to aegisd to inspect kernel capabilities.", color = TextSecondary, fontSize = 13.sp)
                } else {
                    Text(
                        text = probe.toString(2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFBAE6FD)
                    )
                }
            }
        }

        HorizontalDivider(color = Color(0xFF1E293B))

        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF201216))) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("One-Click Traceless Uninstall (Red Line #3)", fontWeight = FontWeight.Bold, color = Crimson)
                Text(
                    "Stops all containers via cgroup.kill, removes v2/v1 cgroup slices, exits aegisd (releasing AUTOCLEAR loops), erases private vault/, and opens Android Uninstall. Zero system/module traces left.",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Button(
                    onClick = onTracelessUninstall,
                    colors = ButtonDefaults.buttonColors(containerColor = Crimson, contentColor = Color.White)
                ) {
                    Text("Wipe & Uninstall Tracelessly", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}
