package io.github.beingnoability.aegisbox.ui.linux

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.MirroredPortEntry
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

/** Calm appliance-grade network configuration and live mirrored localhost ports card for a Linux host. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InstanceNetworkSection(
    cfg: InstanceConfig,
    live: LiveInstanceStatus?,
    hostHasIpv6: Boolean,
    busy: Boolean,
    onSelectNetworkMode: (String) -> Unit,
    onShowMessage: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    val running = live != null && !live.state.equals("Stopped", ignoreCase = true)
    val savedMode = normalizeDesktopNetworkMode(cfg.networkMode)
    val liveMode = live?.let { normalizeDesktopNetworkMode(it.desktopNetworkMode) }
    val pendingRestart = running && liveMode != null && savedMode != liveMode

    GroupedSettingsCard(
        modifier = modifier.testTag("detail_network_section"),
        title = stringResource(R.string.detail_network_title),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(AegisSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (live != null && running) {
                val (badgeText, badgeColor) = when {
                    live.transparentNetActive && hostHasIpv6 ->
                        stringResource(R.string.detail_network_status_transparent_v4_v6) to semantic.statusRunning
                    live.transparentNetActive ->
                        stringResource(R.string.detail_network_status_transparent_v4) to semantic.statusRunning
                    else ->
                        stringResource(R.string.detail_network_status_host_shared) to cs.onSurfaceVariant
                }
                StatusPill(
                    text = badgeText,
                    color = badgeColor,
                    modifier = Modifier.semantics(mergeDescendants = true) {}.testTag("detail_network_live_badge"),
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    "transparent" to stringResource(R.string.detail_network_mode_transparent),
                    "host_shared" to stringResource(R.string.detail_network_mode_host_shared),
                ).forEach { (modeKey, label) ->
                    FilterChip(
                        modifier = Modifier.testTag("detail_network_mode_$modeKey"),
                        selected = savedMode == modeKey,
                        onClick = { onSelectNetworkMode(modeKey) },
                        enabled = !busy,
                        label = {
                            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                    )
                }
            }

            Text(stringResource(R.string.detail_network_subtitle), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)

            if (pendingRestart) {
                Text(
                    text = stringResource(R.string.detail_network_restart_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.statusPaused,
                    modifier = Modifier.testTag("detail_network_restart_hint"),
                )
            }
        }

        if (live != null && running && live.transparentNetActive && live.mirroredPorts.isNotEmpty()) {
            SettingsHairlineDivider()
            val copiedTemplate = stringResource(R.string.detail_network_port_copied, "__URL__")
            val conflictHint = stringResource(R.string.detail_network_port_conflict_hint)
            MirroredPortsBlock(live.mirroredPorts) { entry ->
                val feedback = if (entry.conflict) {
                    conflictHint
                } else {
                    val url = "http://127.0.0.1:${entry.port}"
                    copyPortUrl(context, url)
                    copiedTemplate.replace("__URL__", url)
                }
                if (onShowMessage != null) onShowMessage(feedback)
                else Toast.makeText(context, feedback, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MirroredPortsBlock(ports: List<MirroredPortEntry>, onClickPort: (MirroredPortEntry) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val hasConflict = ports.any { it.conflict }
    val chipShape = RoundedCornerShape(AegisRadius.control)

    Column(
        modifier = Modifier.fillMaxWidth().testTag("detail_network_mirrored_ports").padding(AegisSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.detail_network_mirrored_ports_title), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ports.forEach { entry ->
                val borderColor = if (entry.conflict) semantic.statusPaused.copy(alpha = 0.65f) else cs.outlineVariant
                val bgColor = if (entry.conflict) semantic.statusPaused.copy(alpha = 0.10f) else cs.surfaceContainer
                Surface(
                    modifier = Modifier.clip(chipShape).testTag("detail_mirrored_port_${entry.port}").clickable { onClickPort(entry) },
                    shape = chipShape,
                    color = bgColor,
                    border = BorderStroke(1.dp, borderColor),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (entry.conflict) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = stringResource(R.string.detail_network_port_conflict_cd, entry.port),
                                tint = semantic.statusPaused,
                                modifier = Modifier.size(14.dp).testTag("detail_mirrored_port_conflict_${entry.port}"),
                            )
                        }
                        Text(
                            text = "localhost:${entry.port}",
                            style = MaterialTheme.typography.labelMedium.tabular().copy(fontFamily = FontFamily.Monospace),
                            color = cs.onSurface,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                        if (!entry.conflict) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(13.dp))
                        }
                    }
                }
            }
        }
        Text(
            text = stringResource(if (hasConflict) R.string.detail_network_port_conflict_hint else R.string.detail_network_mirrored_ports_hint),
            style = MaterialTheme.typography.bodySmall,
            color = if (hasConflict) semantic.statusPaused else cs.onSurfaceVariant,
        )
    }
}

private fun normalizeDesktopNetworkMode(raw: String): String =
    if (raw.equals("host_shared", ignoreCase = true)) "host_shared" else "transparent"

private fun copyPortUrl(context: Context, url: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("AegisBox Localhost URL", url))
}
