package io.github.beingnoability.aegisbox.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import kotlinx.coroutines.delay
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SystemDiagnosticsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onRunSelfTest: (Int) -> Unit,
    onLaunch3dGpuDemo: (Int) -> Unit,
    onTestAudioBridge: (Int) -> Unit,
    onShowMessage: (String) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val runningLive = state.liveStatuses.values.firstOrNull { !it.isOci && it.state == "Running" }
    val runningId = runningLive?.id
    val runningHostName = runningId?.let { id ->
        state.configs.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: runningLive.name
    }
    var showDevSmoke by remember { mutableStateOf(false) }
    var showRawJson by remember { mutableStateOf(false) }
    var rawJsonCopySignal by remember { mutableIntStateOf(0) }
    var rawJsonCopied by remember { mutableStateOf(false) }
    LaunchedEffect(rawJsonCopySignal) {
        if (rawJsonCopySignal > 0) {
            rawJsonCopied = true
            delay(2_000L)
            rawJsonCopied = false
        }
    }
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_diagnostics_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            GroupedSettingsCard(title = stringResource(R.string.diag_capabilities_title)) {
                val probe = state.probeJson
                if (probe == null) {
                    Text(
                        stringResource(R.string.diag_connect_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(AegisSpacing.lg),
                    )
                } else {
                    CapabilityChecklist(
                        probe = probe,
                        netRelayActive = state.netRelayActive,
                        hostHasIpv6 = state.hostHasIpv6,
                    )
                }
            }

            GroupedSettingsCard(title = stringResource(R.string.diag_selftest_title)) {
                Column(modifier = Modifier.padding(AegisSpacing.lg), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { runningId?.let(onRunSelfTest) },
                        enabled = runningId != null,
                        shape = btnShape,
                    ) {
                        Text(
                            if (runningHostName != null) "${stringResource(R.string.diag_selftest_run)} ($runningHostName)"
                            else stringResource(R.string.diag_start_linux_first),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (state.selfTestLog.isNotBlank()) {
                        Text(
                            text = state.selfTestLog,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(semantic.terminalCanvas, RoundedCornerShape(AegisRadius.control))
                                .padding(12.dp),
                            color = semantic.terminalInk,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_dev_smoke_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    FilledTonalButton(
                        onClick = { showDevSmoke = !showDevSmoke },
                        shape = btnShape,
                        colors = tonalColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(stringResource(if (showDevSmoke) R.string.action_hide else R.string.action_show), fontSize = 11.sp) }
                }
                if (showDevSmoke) {
                    SettingsHairlineDivider()
                    if (runningId == null) {
                        Text(
                            text = stringResource(R.string.diag_dev_smoke_prereq_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(start = AegisSpacing.lg, end = AegisSpacing.lg, top = 10.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(AegisSpacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { runningId?.let(onLaunch3dGpuDemo) },
                            enabled = runningId != null,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.diag_smoke_gpu)) }
                        FilledTonalButton(
                            onClick = { runningId?.let(onTestAudioBridge) },
                            enabled = runningId != null,
                            shape = btnShape,
                            colors = tonalColors,
                        ) { Text(stringResource(R.string.diag_smoke_audio)) }
                    }
                }
            }

            GroupedSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.diag_raw_json_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.probeJson != null) {
                            val copiedNotice = stringResource(R.string.diag_raw_json_copied)
                            FilledTonalButton(
                                modifier = Modifier.testTag("diag_copy_raw_json_btn"),
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Kernel Probe", state.probeJson.toString(2)))
                                    rawJsonCopySignal++
                                    onShowMessage(copiedNotice)
                                },
                                shape = btnShape,
                                colors = tonalColors,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = stringResource(if (rawJsonCopied) R.string.action_copied else R.string.action_copy),
                                    fontSize = 11.sp,
                                )
                            }
                        }
                        FilledTonalButton(
                            onClick = { showRawJson = !showRawJson },
                            shape = btnShape,
                            colors = tonalColors,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        ) { Text(stringResource(if (showRawJson) R.string.action_hide else R.string.action_show), fontSize = 11.sp) }
                    }
                }
                if (showRawJson && state.probeJson != null) {
                    SettingsHairlineDivider()
                    Text(
                        text = state.probeJson.toString(2),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AegisSpacing.lg)
                            .background(semantic.terminalCanvas, RoundedCornerShape(AegisRadius.control))
                            .padding(12.dp),
                        color = semantic.terminalInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CapabilityChecklist(
    probe: JSONObject,
    netRelayActive: Boolean,
    hostHasIpv6: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val selinuxEnforcing = probe.optBoolean("selinux_enforcing", false)
    val pageKb = probe.optLong("page_size", 4096L) / 1024L
    val tier = probe.optString("security_tier", "L1")
    val kernel = probe.optString("kernel_release", stringResource(R.string.diag_val_unknown))
    val hasTproxy = probe.optBoolean("has_netns_tproxy", false)
    val hasTproxyV6 = probe.optBoolean("has_netns_tproxy_v6", false)
    val hasUts = probe.optBoolean("has_uts_ns", false)
    val hasPidNs = probe.optBoolean("has_pid_ns", false)
    val hasResize2fs = probe.optBoolean("has_resize2fs", false)
    val reserveBytes = probe.optLong("data_reserve_bytes", 0L).takeIf { it > 0L }
        ?: DiskStorageStats.hostReserveBytes(probe.optLong("data_total_bytes", 0L))
    val selinuxLabel = stringResource(if (selinuxEnforcing) R.string.diag_val_enforcing else R.string.diag_val_permissive)
    val networkEngineLabel = when {
        hasTproxy && hasTproxyV6 && netRelayActive -> stringResource(R.string.diag_val_tproxy_v4_v6)
        hasTproxy && netRelayActive -> stringResource(R.string.diag_val_tproxy_v4)
        else -> stringResource(R.string.diag_val_tproxy_fallback)
    }

    // Protection Tier header (2 lines allowed so SELinux Enforcing never truncates at 1.3x)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color = if (selinuxEnforcing) semantic.statusRunning else semantic.statusDanger, size = 7.dp)
        Text(
            text = stringResource(R.string.diag_tier_header, tier, selinuxLabel),
            modifier = Modifier.testTag("diag_tier_header"),
            style = MaterialTheme.typography.titleSmall.tabular(),
            color = cs.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }

    // Stacked 2-line rows for long capability values so labels & values never truncate at 1.3x
    StackedCapabilityRow(
        label = stringResource(R.string.diag_cap_kernel),
        value = kernel,
        labelTag = "diag_cap_kernel_label",
        valueTag = "diag_cap_kernel_value",
        monospace = true,
        selectable = true,
    )

    val shortRows = listOf(
        stringResource(R.string.diag_cap_page_size) to "$pageKb KB",
        stringResource(R.string.diag_cap_selinux) to selinuxLabel,
        stringResource(R.string.diag_cap_tier) to tier,
    )
    shortRows.forEach { (label, value) ->
        CompactCapabilityRow(label = label, value = value)
    }

    StackedCapabilityRow(
        label = stringResource(R.string.diag_cap_tunnel),
        value = networkEngineLabel,
        labelTag = "diag_cap_tunnel_label",
        valueTag = "diag_cap_tunnel_value",
    )

    val netDetailRows = listOf(
        stringResource(R.string.diag_cap_upstream_ipv6) to stringResource(
            if (hostHasIpv6) R.string.diag_val_ipv6_active else R.string.diag_val_ipv6_unavailable,
        ),
        stringResource(R.string.diag_cap_fd_broker) to stringResource(
            if (netRelayActive) R.string.diag_val_active else R.string.diag_val_inactive,
        ),
    )
    netDetailRows.forEach { (label, value) ->
        CompactCapabilityRow(label = label, value = value)
    }

    val nsRows = listOf(
        stringResource(R.string.diag_cap_uts) to stringResource(if (hasUts) R.string.diag_val_supported else R.string.diag_val_unavailable),
        stringResource(R.string.diag_cap_pid_ns) to stringResource(if (hasPidNs) R.string.diag_val_supported else R.string.diag_val_host_filtered),
    )
    nsRows.forEach { (label, value) ->
        CompactCapabilityRow(label = label, value = value)
    }

    StackedCapabilityRow(
        label = stringResource(R.string.diag_cap_storage_guard),
        value = stringResource(
            R.string.diag_val_storage_guard,
            DiskStorageStats.formatBytes(reserveBytes),
            stringResource(if (hasResize2fs) R.string.diag_val_supported else R.string.diag_val_unavailable),
        ),
        labelTag = "diag_cap_storage_guard_label",
        valueTag = "diag_cap_storage_guard_value",
    )

    SettingsHairlineDivider()
    Text(
        text = stringResource(R.string.diag_audio_note),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = AegisSpacing.lg, vertical = 10.dp),
    )
}

@Composable
private fun CompactCapabilityRow(label: String, value: String) {
    val cs = MaterialTheme.colorScheme
    SettingsHairlineDivider()
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.tabular(),
            color = cs.onSurface,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StackedCapabilityRow(
    label: String,
    value: String,
    labelTag: String,
    valueTag: String,
    monospace: Boolean = false,
    selectable: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    SettingsHairlineDivider()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            modifier = Modifier.testTag(labelTag),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        val valueStyle = if (monospace) {
            MaterialTheme.typography.bodySmall.tabular().copy(fontFamily = FontFamily.Monospace)
        } else {
            MaterialTheme.typography.bodyMedium.tabular()
        }
        val valueText: @Composable () -> Unit = {
            Text(
                text = value,
                modifier = Modifier.testTag(valueTag),
                style = valueStyle,
                color = cs.onSurface,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selectable) SelectionContainer { valueText() } else valueText()
    }
}
