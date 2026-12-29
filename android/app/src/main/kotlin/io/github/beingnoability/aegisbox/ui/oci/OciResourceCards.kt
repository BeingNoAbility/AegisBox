package io.github.beingnoability.aegisbox.ui.oci

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.DangerConfirmDialog
import io.github.beingnoability.aegisbox.ui.components.ResizeDiskDialog
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.tabular
import java.util.Locale

@Composable
fun OciImageCard(
    image: OciImageRecord,
    referencingCount: Int,
    daemonConnected: Boolean,
    busy: Boolean,
    onRun: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        val body = if (referencingCount > 0) {
            stringResource(R.string.confirm_delete_image_refs_body, image.reference, referencingCount)
        } else {
            stringResource(R.string.confirm_delete_image_body, image.reference)
        }
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_image_title),
            message = body,
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_image_${image.id}",
        )
    }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    AegisCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = image.reference, fontSize = 14.sp)
                val mb = String.format(Locale.US, "%.1f MB", image.totalBytes / (1024.0 * 1024.0))
                val layersLabel = stringResource(
                    if (image.layerDigests.size == 1) R.string.oci_image_layers_one else R.string.oci_image_layers_other,
                    image.layerDigests.size,
                )
                Text(
                    text = "linux/${image.arch} · $layersLabel · $mb",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (referencingCount > 0) {
                StatusPill(
                    text = stringResource(R.string.oci_image_used_badge, referencingCount),
                    color = cs.onSurfaceVariant,
                    showDot = false,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onRun,
                enabled = daemonConnected && !busy,
                shape = btnShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            ) { Text(stringResource(R.string.oci_ct_run), fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
            OutlinedButton(
                modifier = Modifier.testTag("image_delete_${image.id}"),
                onClick = { showDeleteConfirm = true },
                enabled = !busy,
                shape = btnShape,
                border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text(stringResource(R.string.action_delete), color = cs.error, fontSize = 12.sp) }
        }
    }
}

@Composable
fun OciVolumeCard(
    volume: OciVolumeConfig,
    referencingNames: List<String>,
    busy: Boolean,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    allocatedBytes: Long? = null,
    hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
    daemonConnected: Boolean = false,
    mountedByRunning: Boolean = false,
    onResize: (Int) -> Unit = {},
    onTrim: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val inUse = referencingNames.isNotEmpty()
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showResizeDialog by remember { mutableStateOf(false) }
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    if (showDeleteConfirm) {
        DangerConfirmDialog(
            title = stringResource(R.string.confirm_delete_volume_title),
            message = stringResource(R.string.confirm_delete_volume_body, volume.name),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = { showDeleteConfirm = false; onDelete() },
            onDismiss = { showDeleteConfirm = false },
            testTagPrefix = "delete_volume_${volume.name}",
        )
    }
    if (showResizeDialog) {
        ResizeDiskDialog(
            targetName = volume.name,
            currentGb = volume.sizeGb,
            safeMaxGb = hostStorage.safeMaxVolumeGb,
            hostAvailBytes = hostStorage.availBytes,
            onDismiss = { showResizeDialog = false },
            onConfirm = { newGb ->
                showResizeDialog = false
                onResize(newGb)
            },
            testTagPrefix = "resize_volume_${volume.name}",
        )
    }

    AegisCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SingleLineTitle(text = volume.name, fontSize = 14.sp)
                val sizeLabel = if (allocatedBytes != null) {
                    stringResource(R.string.oci_vol_usage_meta, DiskStorageStats.formatBytes(allocatedBytes), volume.sizeGb)
                } else {
                    stringResource(R.string.oci_volume_size_meta, volume.sizeGb)
                }
                Text(
                    text = sizeLabel + if (inUse) " · ${referencingNames.joinToString(", ")}" else "",
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (inUse) {
                StatusPill(
                    text = stringResource(R.string.oci_volume_in_use_badge, referencingNames.size),
                    color = cs.onSurfaceVariant,
                    showDot = false,
                )
            }
        }
        if (mountedByRunning) {
            Text(
                text = stringResource(R.string.oci_vol_stop_to_manage_hint),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hostStorage.hasResize2fs) {
                FilledTonalButton(
                    modifier = Modifier.testTag("volume_resize_${volume.name}"),
                    onClick = { showResizeDialog = true },
                    enabled = daemonConnected && !busy && !mountedByRunning,
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) { Text(stringResource(R.string.oci_vol_resize_btn), fontSize = 12.sp) }
            }
            FilledTonalButton(
                modifier = Modifier.testTag("volume_trim_${volume.name}"),
                onClick = onTrim,
                enabled = daemonConnected && !busy && !mountedByRunning,
                shape = btnShape,
                colors = tonalColors,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) { Text(stringResource(R.string.oci_vol_trim_btn), fontSize = 12.sp) }
            OutlinedButton(
                modifier = Modifier.testTag("volume_delete_${volume.name}"),
                onClick = { showDeleteConfirm = true },
                enabled = !busy && !inUse,
                shape = btnShape,
                border = BorderStroke(1.dp, if (inUse) cs.outlineVariant else cs.error.copy(alpha = 0.4f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    stringResource(R.string.action_delete),
                    color = if (inUse) cs.onSurfaceVariant else cs.error,
                    fontSize = 12.sp,
                )
            }
        }
    }
}
