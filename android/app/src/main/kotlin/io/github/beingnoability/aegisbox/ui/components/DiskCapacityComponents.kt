package io.github.beingnoability.aegisbox.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import io.github.beingnoability.aegisbox.ui.theme.tabular

/**
 * Unified Calm Precision capacity selector shared across Linux host creation,
 * OCI Named Volume creation, and OCI container rootfs creation.
 * - Single-source-of-truth upper cap strictly bounded by `safeMaxGb`.
 * - Single compact row of preset chips + "Match Available" + "Custom" (input expands only when tapped).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiskCapacitySelector(
    sizeGb: Int,
    minGb: Int,
    safeMaxGb: Int,
    hostAvailBytes: Long,
    presets: List<Int>,
    onSelectGb: (Int) -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.disk_capacity_limit_label),
    showReassurance: Boolean = true,
    testTagPrefix: String = "disk_cap",
    onValidityChanged: (Boolean) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val effectiveMax = safeMaxGb.coerceAtLeast(minGb)
    val clampedSize = sizeGb.coerceIn(minGb, effectiveMax)
    val visiblePresets = remember(presets, minGb, effectiveMax) {
        presets.filter { it in minGb..effectiveMax }.distinct()
    }
    var customExpanded by remember { mutableStateOf(false) }
    var customText by remember { mutableStateOf(clampedSize.toString()) }
    val parsedCustom = customText.trim().toIntOrNull()
    val customValid = parsedCustom != null && parsedCustom in minGb..effectiveMax
    val selectorValid = !customExpanded || customValid

    LaunchedEffect(selectorValid) {
        onValidityChanged(selectorValid)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hostAvailBytes > 0L) {
                Text(
                    text = stringResource(R.string.disk_phone_avail_fmt, DiskStorageStats.formatBytes(hostAvailBytes)),
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            visiblePresets.forEach { gb ->
                val selected = !customExpanded && clampedSize == gb
                FilterChip(
                    modifier = Modifier.testTag("${testTagPrefix}_preset_$gb"),
                    selected = selected,
                    onClick = {
                        customExpanded = false
                        customText = gb.toString()
                        onSelectGb(gb)
                    },
                    label = { Text("$gb GB", style = MaterialTheme.typography.labelMedium.tabular()) },
                )
            }
            if (effectiveMax > (visiblePresets.lastOrNull() ?: 0)) {
                val selected = !customExpanded && clampedSize == effectiveMax
                FilterChip(
                    modifier = Modifier.testTag("${testTagPrefix}_match_avail"),
                    selected = selected,
                    onClick = {
                        customExpanded = false
                        customText = effectiveMax.toString()
                        onSelectGb(effectiveMax)
                    },
                    label = {
                        Text(
                            stringResource(R.string.disk_match_available, effectiveMax),
                            style = MaterialTheme.typography.labelMedium.tabular(),
                        )
                    },
                )
            }
            FilterChip(
                modifier = Modifier.testTag("${testTagPrefix}_custom_chip"),
                selected = customExpanded || (clampedSize !in visiblePresets && clampedSize != effectiveMax),
                onClick = {
                    customExpanded = !customExpanded
                    customText = clampedSize.toString()
                },
                label = { Text(stringResource(R.string.disk_custom_chip), style = MaterialTheme.typography.labelMedium) },
            )
        }
        if (customExpanded) {
            OutlinedTextField(
                value = customText,
                onValueChange = { raw ->
                    val filtered = raw.filter { it.isDigit() }.take(4)
                    customText = filtered
                    filtered.toIntOrNull()?.let { v ->
                        if (v in minGb..effectiveMax) onSelectGb(v)
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag("${testTagPrefix}_custom_input"),
                singleLine = true,
                isError = !customValid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = RoundedCornerShape(AegisRadius.control),
                label = { Text(stringResource(R.string.disk_custom_range_hint, minGb, effectiveMax), fontSize = 12.sp) },
                suffix = { Text("GB", style = MaterialTheme.typography.labelMedium.tabular()) },
                supportingText = if (!customValid) {
                    {
                        Text(
                            text = stringResource(R.string.disk_capacity_range_error, minGb, effectiveMax),
                            modifier = Modifier.testTag("${testTagPrefix}_custom_error"),
                            color = cs.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else null,
                colors = aegisTextFieldColors(),
            )
        }
        if (showReassurance) {
            Text(
                text = stringResource(R.string.disk_sparse_reassurance),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/**
 * Calm dual-metric storage header + 4.dp progress bar (smoothly shifts to muted amber > 85%).
 */
@Composable
fun DiskUsageMeter(
    allocatedBytes: Long,
    logicalGb: Int,
    modifier: Modifier = Modifier,
    deltaAllocatedBytes: Long = 0L,
    caption: String? = null,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val totalBytes = logicalGb.toLong().coerceAtLeast(1L) * DiskStorageStats.GIB
    val effectiveUsed = allocatedBytes + deltaAllocatedBytes
    val fraction = (effectiveUsed.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    val barColor = if (fraction >= 0.85f) semantic.statusPaused else cs.primary

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.disk_used_phone_fmt, DiskStorageStats.formatBytes(effectiveUsed)),
                style = MaterialTheme.typography.bodyMedium.tabular(),
                color = cs.onSurface,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.disk_cap_limit_fmt, logicalGb),
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = cs.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
            color = barColor,
            trackColor = cs.surfaceContainerHighest,
        )
        if (!caption.isNullOrBlank()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/**
 * Grow-only offline disk expansion dialog (strictly `newGb > currentGb && newGb <= safeMaxGb`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResizeDiskDialog(
    targetName: String,
    currentGb: Int,
    safeMaxGb: Int,
    hostAvailBytes: Long,
    onDismiss: () -> Unit,
    onConfirm: (newSizeGb: Int) -> Unit,
    testTagPrefix: String = "resize_disk",
) {
    val cs = MaterialTheme.colorScheme
    val minNewGb = currentGb + 1
    val canGrow = safeMaxGb >= minNewGb
    val defaultNewGb = if (canGrow) minOf(currentGb + 16, safeMaxGb).coerceAtLeast(minNewGb) else minNewGb
    var selectedGb by remember(currentGb, safeMaxGb) { mutableIntStateOf(defaultNewGb) }
    var customExpanded by remember { mutableStateOf(false) }
    var customText by remember(defaultNewGb) { mutableStateOf(defaultNewGb.toString()) }

    val quickTargets = remember(currentGb, safeMaxGb) {
        buildList {
            listOf(currentGb + 8, currentGb + 16, currentGb + 32, 64, 128, safeMaxGb).forEach { cand ->
                if (cand in minNewGb..safeMaxGb && cand !in this) add(cand)
            }
        }.sorted().take(4)
    }

    val effectiveTarget = if (customExpanded) customText.trim().toIntOrNull() else selectedGb
    val valid = canGrow && effectiveTarget != null && effectiveTarget in minNewGb..safeMaxGb

    AlertDialog(
        modifier = Modifier.testTag("${testTagPrefix}_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = {
            Text(
                stringResource(R.string.disk_resize_title, targetName),
                style = MaterialTheme.typography.titleMedium,
                color = cs.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!canGrow) {
                    Text(
                        stringResource(R.string.disk_resize_no_headroom, currentGb, safeMaxGb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.disk_resize_transition,
                            currentGb,
                            effectiveTarget ?: defaultNewGb,
                        ),
                        style = MaterialTheme.typography.titleSmall.tabular(),
                        color = cs.primary,
                    )
                    if (hostAvailBytes > 0L) {
                        Text(
                            text = stringResource(R.string.disk_resize_max_hint, DiskStorageStats.formatBytes(hostAvailBytes), safeMaxGb),
                            style = MaterialTheme.typography.bodySmall.tabular(),
                            color = cs.onSurfaceVariant,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        quickTargets.forEach { gb ->
                            val isMax = gb == safeMaxGb && gb > (quickTargets.getOrNull(quickTargets.size - 2) ?: 0)
                            FilterChip(
                                selected = !customExpanded && selectedGb == gb,
                                onClick = {
                                    customExpanded = false
                                    selectedGb = gb
                                    customText = gb.toString()
                                },
                                label = {
                                    Text(
                                        if (isMax && quickTargets.size > 1) stringResource(R.string.disk_match_available, gb) else "$gb GB",
                                        style = MaterialTheme.typography.labelMedium.tabular(),
                                    )
                                },
                            )
                        }
                        FilterChip(
                            selected = customExpanded,
                            onClick = { customExpanded = !customExpanded },
                            label = { Text(stringResource(R.string.disk_custom_chip), style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                    if (customExpanded) {
                        OutlinedTextField(
                            value = customText,
                            onValueChange = { raw -> customText = raw.filter { it.isDigit() }.take(4) },
                            modifier = Modifier.fillMaxWidth().testTag("${testTagPrefix}_custom_input"),
                            singleLine = true,
                            isError = !valid,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(AegisRadius.control),
                            label = { Text(stringResource(R.string.disk_custom_range_hint, minNewGb, safeMaxGb), fontSize = 12.sp) },
                            suffix = { Text("GB", style = MaterialTheme.typography.labelMedium.tabular()) },
                            supportingText = if (!valid) {
                                {
                                    Text(
                                        text = stringResource(R.string.disk_capacity_range_error, minNewGb, safeMaxGb),
                                        modifier = Modifier.testTag("${testTagPrefix}_custom_error"),
                                        color = cs.error,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            } else null,
                            colors = aegisTextFieldColors(),
                        )
                    }
                    Text(
                        stringResource(R.string.disk_resize_lossless_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("${testTagPrefix}_confirm"),
                enabled = valid,
                shape = RoundedCornerShape(AegisRadius.control),
                onClick = { effectiveTarget?.let(onConfirm) },
            ) { Text(stringResource(R.string.disk_resize_action), fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = cs.onSurfaceVariant)
            }
        },
    )
}
