package io.github.beingnoability.aegisbox.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.*
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@Composable
fun UsbPassthroughSheetHost(
    vm: AegisViewModel,
    state: AegisUiState,
    targetInstanceId: Int?,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val usb by vm.usbState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current

    DisposableEffect(targetInstanceId) {
        vm.setUsbSheetVisible(targetInstanceId != null)
        onDispose { vm.setUsbSheetVisible(false) }
    }

    LaunchedEffect(usb.lastBannerEventId) {
        val eventId = usb.lastBannerEventId
        val banner = usb.lastBanner
        if (eventId > 0L && banner != null) {
            val message = banner.resolve(context)
            vm.consumeUsbBanner(eventId)
            if (message.isNotBlank()) onShowMessage(message)
        }
    }

    val instanceNames = remember(state.configs) { state.configs.associate { it.id to it.name } }

    if (targetInstanceId != null) {
        UsbDevicesSheet(
            targetInstanceId = targetInstanceId,
            usb = usb,
            instanceNames = instanceNames,
            onAttach = { sysfsId -> vm.attachUsbDevice(targetInstanceId, sysfsId) },
            onDetach = { ownerId, sysfsId -> vm.detachUsbDevice(ownerId, sysfsId, forceKillHolders = false) },
            onCopyPath = { path ->
                copyUsbPath(context, path)
                onShowMessage(resources.getString(R.string.usb_path_copied_fmt, path))
            },
            onDismiss = onDismiss,
        )
    }

    usb.pendingForceDetach?.let { prompt ->
        val ownerHostName = instanceNames[prompt.instanceId]?.takeIf { it.isNotBlank() } ?: "Host #${prompt.instanceId}"
        UsbForceDetachDialog(
            prompt = prompt,
            ownerHostName = ownerHostName,
            onDismiss = { vm.dismissUsbForceDetachPrompt() },
            onConfirm = { vm.detachUsbDevice(prompt.instanceId, prompt.device.sysfsId, forceKillHolders = true) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UsbDevicesSheet(
    targetInstanceId: Int,
    usb: UsbPassthroughUiState,
    instanceNames: Map<Int, String>,
    onAttach: (sysfsId: String) -> Unit,
    onDetach: (instanceId: Int, sysfsId: String) -> Unit,
    onCopyPath: (path: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var pendingCrossHostDetach by remember { mutableStateOf<Pair<UsbDeviceUiInfo, Int>?>(null) }

    LaunchedEffect(usb.devices, pendingCrossHostDetach) {
        val pending = pendingCrossHostDetach ?: return@LaunchedEffect
        val stillAttached = usb.devices.any { it.sysfsId == pending.first.sysfsId && it.attachedInstanceId == pending.second }
        if (!stillAttached) pendingCrossHostDetach = null
    }

    pendingCrossHostDetach?.let { (dev, ownerId) ->
        val ownerName = instanceNames[ownerId]?.takeIf { it.isNotBlank() } ?: "Host #$ownerId"
        val devLabel = dev.productName.ifBlank { stringResource(R.string.usb_device_fallback_name_fmt, dev.vidHex, dev.pidHex) }
        AlertDialog(
            modifier = Modifier.testTag("usb_cross_host_detach_dialog"),
            onDismissRequest = { pendingCrossHostDetach = null },
            shape = RoundedCornerShape(AegisRadius.dialog),
            containerColor = cs.surfaceContainerLow,
            title = { Text(stringResource(R.string.usb_cross_host_detach_title, ownerName), style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
            text = { Text(stringResource(R.string.usb_cross_host_detach_body_fmt, devLabel, ownerName), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) },
            confirmButton = {
                Button(
                    modifier = Modifier.testTag("usb_cross_host_detach_confirm_btn"),
                    onClick = {
                        pendingCrossHostDetach = null
                        onDetach(ownerId, dev.sysfsId)
                    },
                    shape = RoundedCornerShape(AegisRadius.control),
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
                ) { Text(stringResource(R.string.usb_action_detach), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
            dismissButton = {
                TextButton(modifier = Modifier.testTag("usb_cross_host_detach_cancel_btn"), onClick = { pendingCrossHostDetach = null }) {
                    Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant)
                }
            },
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = AegisSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.md),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SingleLineTitle(stringResource(R.string.usb_devices_title), Modifier.testTag("usb_devices_title"), fontSize = 18.sp)
                Text(stringResource(R.string.usb_devices_subtitle), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            if (usb.devices.isEmpty()) {
                AegisCard(containerColor = cs.surfaceContainer) {
                    Text(
                        text = stringResource(R.string.usb_devices_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.testTag("usb_devices_empty"),
                    )
                }
            } else {
                usb.devices.forEach { dev ->
                    UsbDeviceCard(
                        dev = dev,
                        targetInstanceId = targetInstanceId,
                        busy = usb.busySysfsId == dev.sysfsId,
                        instanceNames = instanceNames,
                        onAttach = onAttach,
                        onDetach = { ownerId, sysfsId ->
                            if (ownerId != targetInstanceId) {
                                pendingCrossHostDetach = dev to ownerId
                            } else {
                                onDetach(ownerId, sysfsId)
                            }
                        },
                        onCopyPath = onCopyPath,
                    )
                }
            }
            Spacer(Modifier.height(AegisSpacing.lg))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsbDeviceCard(
    dev: UsbDeviceUiInfo,
    targetInstanceId: Int,
    busy: Boolean,
    instanceNames: Map<Int, String>,
    onAttach: (String) -> Unit,
    onDetach: (Int, String) -> Unit,
    onCopyPath: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val ownerId = dev.attachedInstanceId
    val attachedHere = ownerId == targetInstanceId
    val attachedElsewhere = ownerId != null && ownerId != targetInstanceId
    val friendlyName = dev.productName.ifBlank { stringResource(R.string.usb_device_fallback_name_fmt, dev.vidHex, dev.pidHex) }
    val (statusLabel, statusColor) = when {
        attachedHere -> stringResource(R.string.usb_status_attached) to semantic.statusRunning
        attachedElsewhere -> stringResource(R.string.usb_status_in_use) to semantic.statusPaused
        else -> stringResource(R.string.usb_status_available) to cs.outline
    }
    val btnShape = RoundedCornerShape(AegisRadius.control)

    AegisCard(modifier = Modifier.testTag("usb_device_card_${dev.sysfsId}"), containerColor = cs.surfaceContainer) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(friendlyName, style = MaterialTheme.typography.titleSmall, color = cs.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (dev.manufacturer.isNotBlank()) {
                    Text(dev.manufacturer, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            StatusPill(text = statusLabel, color = statusColor)
        }

        if (attachedHere) {
            val paths = dev.attachedPaths.ifEmpty { (dev.ttyNodes + dev.devNode).filter { it.isNotBlank() } }
            if (paths.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    paths.forEachIndexed { idx, path ->
                        UsbCopyPathChip(path = path, tag = "usb_copy_path_${dev.sysfsId}_$idx", onClick = { onCopyPath(path) })
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (attachedElsewhere) {
                val otherName = instanceNames[ownerId]?.takeIf { it.isNotBlank() } ?: "#$ownerId"
                Text(
                    stringResource(R.string.usb_in_use_by_fmt, otherName),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                    modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }

            if (ownerId == null) {
                FilledTonalButton(
                    modifier = Modifier.testTag("usb_attach_btn_${dev.sysfsId}"), enabled = !busy, shape = btnShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(cs.primaryContainer, cs.onPrimaryContainer),
                    onClick = { onAttach(dev.sysfsId) },
                ) {
                    if (busy) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = cs.onPrimaryContainer); Spacer(Modifier.width(6.dp)) }
                    Text(stringResource(R.string.usb_action_attach), maxLines = 1, softWrap = false)
                }
            } else {
                OutlinedButton(
                    modifier = Modifier.testTag("usb_detach_btn_${dev.sysfsId}"), enabled = !busy, shape = btnShape,
                    border = BorderStroke(1.dp, cs.outline), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    onClick = { onDetach(ownerId, dev.sysfsId) },
                ) {
                    if (busy) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = cs.onSurface); Spacer(Modifier.width(6.dp)) }
                    Text(stringResource(R.string.usb_action_detach), color = cs.onSurface, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun UsbCopyPathChip(path: String, tag: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(AegisRadius.control)
    Surface(
        modifier = Modifier.clip(shape).testTag(tag).clickable(onClick = onClick),
        shape = shape, color = cs.surfaceContainerLow, border = BorderStroke(1.dp, cs.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                path, style = MaterialTheme.typography.labelMedium.tabular().copy(fontFamily = FontFamily.Monospace),
                color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            Icon(Icons.Rounded.ContentCopy, stringResource(R.string.usb_copy_path_cd), Modifier.size(13.dp), tint = cs.onSurfaceVariant)
        }
    }
}

@Composable
fun UsbForceDetachDialog(
    prompt: UsbForceDetachPrompt,
    ownerHostName: String = "Host #${prompt.instanceId}",
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val resources = LocalResources.current
    val holderSummary = prompt.holders
        .distinctBy { it.pid to it.comm.trim() }
        .take(3)
        .joinToString(", ") { holder ->
            val comm = holder.comm.trim().ifBlank { "Linux" }
            if (holder.pid > 0) resources.getString(R.string.usb_force_detach_holder_pid_fmt, comm, holder.pid) else comm
        }
        .ifBlank { "Linux" }
    AlertDialog(
        modifier = Modifier.testTag("usb_force_detach_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = { Text(stringResource(R.string.usb_force_detach_title), style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
        text = { Text(stringResource(R.string.usb_force_detach_body_host_fmt, ownerHostName, holderSummary), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("usb_force_detach_confirm_btn"),
                onClick = onConfirm,
                shape = RoundedCornerShape(AegisRadius.control),
                colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
            ) { Text(stringResource(R.string.usb_force_detach_confirm), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        dismissButton = {
            TextButton(modifier = Modifier.testTag("usb_force_detach_cancel_btn"), onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant)
            }
        },
    )
}

@Composable
fun InstanceUsbSummaryRow(instanceId: Int, devices: List<UsbDeviceUiInfo>, visible: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    if (!visible || devices.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    val attached = devices.filter { it.attachedInstanceId == instanceId }
    val summary = if (attached.isNotEmpty()) {
        val first = attached.first()
        val firstPath = first.attachedPaths.firstOrNull() ?: first.ttyNodes.firstOrNull() ?: first.devNode.ifBlank { first.productName }
        stringResource(R.string.usb_detail_summary_attached_fmt, attached.size, firstPath)
    } else {
        stringResource(R.string.usb_detail_summary_available_fmt, devices.count { it.attachedInstanceId == null })
    }
    SettingsHairlineDivider()
    Row(
        modifier = Modifier.fillMaxWidth().testTag("detail_usb_devices_row").clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Usb, contentDescription = null, tint = if (attached.isNotEmpty()) cs.primary else cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.usb_devices_title), style = MaterialTheme.typography.bodyLarge, color = if (enabled) cs.onSurface else cs.onSurfaceVariant, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MaterialTheme.typography.bodySmall.tabular(), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}

private fun copyUsbPath(context: Context, path: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("AegisBox USB Path", path))
}
