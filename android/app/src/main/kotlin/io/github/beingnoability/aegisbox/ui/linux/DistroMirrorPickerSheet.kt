package io.github.beingnoability.aegisbox.ui.linux

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.DistroMirrorPreset
import io.github.beingnoability.aegisbox.core.MirrorProbeResult
import io.github.beingnoability.aegisbox.core.MirrorRegion
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import io.github.beingnoability.aegisbox.ui.theme.tabular
import java.util.Locale

@Composable
internal fun isChineseUiLocale(): Boolean {
    val locales = LocalConfiguration.current.locales
    return !locales.isEmpty && locales[0]?.language.equals("zh", ignoreCase = true) == true
}

@Composable
internal fun formatMirrorSummaryLabel(
    distroId: String?,
    arch: String,
    selectedMirrorId: String,
    customMirrorUrl: String,
    globalDefaultId: String,
): String {
    val zh = isChineseUiLocale()
    if (distroId == null) {
        val p = DistroMirrorCatalog.presetById(selectedMirrorId) ?: DistroMirrorCatalog.OFFICIAL
        return p.localizedName(zh)
    }
    val resolved = DistroMirrorCatalog.resolveEffectiveMirror(
        distroId = distroId,
        arch = arch,
        instanceMirrorId = selectedMirrorId,
        customMirrorUrl = customMirrorUrl,
        globalDefaultId = globalDefaultId,
    )
    if (resolved.effectiveMirrorId == DistroMirrorCatalog.ID_CUSTOM) {
        return stringResource(R.string.mirror_custom_summary_fmt, resolved.customUrl.removePrefix("https://"))
    }
    val name = (resolved.preset ?: DistroMirrorCatalog.OFFICIAL).localizedName(zh)
    return when {
        resolved.fellBackToOfficial -> stringResource(R.string.mirror_fallback_official_fmt, name)
        resolved.inheritedFromGlobal -> stringResource(R.string.mirror_follow_default_fmt, name)
        else -> name
    }
}

@Composable
internal fun DistroMirrorSummaryRow(
    title: String,
    summary: String,
    enabled: Boolean = true,
    testTag: String = "distro_mirror_row",
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AegisSpacing.lg, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) cs.onSurface else cs.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}

/**
 * Shared appliance-grade mirror selection & low-data speed-test bottom sheet reused by:
 * - Create Linux Host sheet (`distroId != null`, `allowCustomUrl = true`)
 * - Instance Detail screen (`distroId != null`, `allowCustomUrl = true`)
 * - Global Mirrors & Registries settings (`distroId == null`, `allowCustomUrl = false`)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DistroMirrorPickerSheet(
    distroId: String?,
    arch: String,
    selectedMirrorId: String,
    customMirrorUrl: String = "",
    globalDefaultId: String = DistroMirrorCatalog.ID_OFFICIAL,
    allowInheritDefault: Boolean = distroId != null,
    allowCustomUrl: Boolean = distroId != null,
    speedState: DistroMirrorSpeedUiState,
    onLoadCached: () -> Unit,
    onRunSpeedTest: (customUrl: String) -> Unit,
    onCancelSpeedTest: () -> Unit,
    onSelectMirror: (mirrorId: String, customUrl: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val zh = isChineseUiLocale()
    val scopeKey = distroId?.takeIf { it.isNotBlank() } ?: "global"
    val scopeMatches = speedState.scopeKey == scopeKey
    val results = if (scopeMatches) speedState.results else emptyMap()
    val testing = scopeMatches && speedState.testing
    val fastestId = if (scopeMatches && !testing) speedState.fastestId else null

    val basePresets = remember(distroId, arch) {
        if (distroId != null) DistroMirrorCatalog.presetsForDistro(distroId, arch)
        else DistroMirrorCatalog.PRESETS
    }
    val orderedPresets = remember(basePresets, scopeMatches, testing, speedState.rankedIds) {
        if (!scopeMatches || testing || speedState.rankedIds.isEmpty()) {
            basePresets
        } else {
            val rankIndex = speedState.rankedIds.withIndex().associate { (i, id) -> id to i }
            basePresets.sortedBy { rankIndex[it.id] ?: Int.MAX_VALUE }
        }
    }

    var customInput by remember(customMirrorUrl) { mutableStateOf(customMirrorUrl) }
    var customErr by remember { mutableStateOf<String?>(null) }
    val invalidCustomErrText = stringResource(R.string.mirror_custom_err_invalid)

    LaunchedEffect(scopeKey) { onLoadCached() }
    DisposableEffect(Unit) { onDispose { onCancelSpeedTest() } }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleLineTitle(
                    text = stringResource(R.string.mirror_picker_title),
                    fontSize = 18.sp,
                    modifier = Modifier.weight(1f),
                )
                if (testing) {
                    OutlinedButton(
                        modifier = Modifier.testTag("mirror_speed_cancel_btn"),
                        onClick = onCancelSpeedTest,
                        shape = btnShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.action_cancel), fontSize = 12.sp)
                    }
                } else {
                    FilledTonalButton(
                        modifier = Modifier.testTag("mirror_speed_test_btn"),
                        onClick = { onRunSpeedTest(if (allowCustomUrl) customInput.trim() else "") },
                        shape = btnShape,
                        colors = tonalColors,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.mirror_speed_test_btn), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            Text(
                text = stringResource(R.string.mirror_picker_hint),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )

            if (fastestId != null) {
                val fastPreset = orderedPresets.firstOrNull { it.id == fastestId }
                if (fastPreset != null) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth().testTag("mirror_use_fastest_btn"),
                        onClick = {
                            onSelectMirror(fastPreset.id, "")
                            onDismiss()
                        },
                        shape = btnShape,
                        colors = tonalColors,
                    ) {
                        Text(
                            text = stringResource(R.string.mirror_apply_fastest_btn, fastPreset.localizedName(zh)),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (allowInheritDefault) {
                val globalPreset = DistroMirrorCatalog.presetById(globalDefaultId) ?: DistroMirrorCatalog.OFFICIAL
                val active = selectedMirrorId.isBlank()
                AegisCard(
                    modifier = Modifier.testTag("mirror_opt_default").semantics { selected = active },
                    containerColor = if (active) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                    onClick = {
                        onSelectMirror("", "")
                        onDismiss()
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (active) {
                            Icon(Icons.Rounded.CheckCircle, null, tint = cs.primary, modifier = Modifier.size(16.dp))
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.mirror_follow_global_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                            Text(
                                text = stringResource(R.string.mirror_follow_global_sub, globalPreset.localizedName(zh)),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            orderedPresets.forEach { preset ->
                val active = selectedMirrorId.equals(preset.id, ignoreCase = true)
                val probe = results[preset.id]
                val isFastest = fastestId == preset.id
                val rootfsFallbackNote = distroId != null && !preset.supportsRootfs(distroId)
                MirrorPresetRow(
                    preset = preset,
                    useChinese = zh,
                    active = active,
                    isFastest = isFastest,
                    testing = testing,
                    probe = probe,
                    rootfsFallbackNote = rootfsFallbackNote,
                    semanticRunningColor = semantic.statusRunning,
                    onClick = {
                        onSelectMirror(preset.id, "")
                        onDismiss()
                    },
                )
            }

            if (allowCustomUrl) {
                val customActive = selectedMirrorId.equals(DistroMirrorCatalog.ID_CUSTOM, ignoreCase = true)
                HorizontalDivider(thickness = 0.75.dp, color = cs.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth().semantics { selected = customActive },
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (customActive) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = cs.primary, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = stringResource(R.string.mirror_custom_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                }
                Text(
                    text = stringResource(R.string.mirror_custom_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = customInput,
                    onValueChange = { customInput = it; customErr = null },
                    modifier = Modifier.fillMaxWidth().testTag("mirror_custom_url_input"),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = btnShape,
                    label = { Text(stringResource(R.string.mirror_custom_label), fontSize = 12.sp) },
                    placeholder = { Text(customPlaceholderFor(distroId, arch), fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    colors = aegisTextFieldColors(),
                )
                customErr?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = cs.error)
                }
                results[DistroMirrorCatalog.ID_CUSTOM]?.let { customProbe ->
                    Text(
                        text = formatProbeMetricText(customProbe),
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = if (customProbe.reachable) semantic.statusRunning else cs.error,
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth().testTag("mirror_custom_apply_btn"),
                    shape = btnShape,
                    onClick = {
                        val validated = DistroMirrorCatalog.normalizeAndValidateCustomUrl(customInput)
                        validated.onSuccess { clean ->
                            customErr = null
                            onSelectMirror(DistroMirrorCatalog.ID_CUSTOM, clean)
                            onDismiss()
                        }.onFailure {
                            customErr = invalidCustomErrText
                        }
                    },
                ) {
                    Text(stringResource(R.string.mirror_custom_apply_btn), fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun MirrorPresetRow(
    preset: DistroMirrorPreset,
    useChinese: Boolean,
    active: Boolean,
    isFastest: Boolean,
    testing: Boolean,
    probe: MirrorProbeResult?,
    rootfsFallbackNote: Boolean,
    semanticRunningColor: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val regionLabel = when (preset.region) {
        MirrorRegion.OFFICIAL -> stringResource(R.string.mirror_region_official)
        MirrorRegion.CHINA -> stringResource(R.string.mirror_region_china)
        MirrorRegion.GLOBAL -> stringResource(R.string.mirror_region_global)
    }
    AegisCard(
        modifier = Modifier.testTag("mirror_opt_${preset.id}").semantics { selected = active },
        containerColor = if (active) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
        borderColor = if (isFastest) semanticRunningColor.copy(alpha = 0.45f) else null,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (active) {
                Icon(Icons.Rounded.CheckCircle, null, tint = cs.primary, modifier = Modifier.size(16.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = preset.localizedName(useChinese),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = if (rootfsFallbackNote) {
                    "$regionLabel · ${stringResource(R.string.mirror_rootfs_fallback_note)}"
                } else {
                    regionLabel
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isFastest) {
                        StatusPill(text = stringResource(R.string.mirror_badge_fastest), color = semanticRunningColor)
                    }
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            when {
                probe != null -> {
                    Text(
                        text = formatProbeMetricText(probe),
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = if (probe.reachable) semanticRunningColor else cs.error,
                        maxLines = 1,
                    )
                }
                testing -> {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                }
            }
        }
    }
}

@Composable
private fun formatProbeMetricText(res: MirrorProbeResult): String {
    if (!res.reachable) return stringResource(R.string.mirror_probe_unreachable)
    val mbps = res.throughputMBps
    return when {
        mbps == null -> "${res.ttfbMs} ms"
        mbps >= 0.1 -> String.format(Locale.US, "%d ms · %.1f MB/s", res.ttfbMs, mbps)
        else -> String.format(Locale.US, "%d ms · %d KB/s", res.ttfbMs, (mbps * 1024.0).toInt().coerceAtLeast(1))
    }
}

private fun customPlaceholderFor(distroId: String?, arch: String): String = when (distroId) {
    DistroMirrorCatalog.DISTRO_ALPINE -> "https://mirror.example.edu/alpine"
    DistroMirrorCatalog.DISTRO_UBUNTU -> if (arch == "aarch64") {
        "https://mirror.example.edu/ubuntu-ports"
    } else {
        "https://mirror.example.edu/ubuntu"
    }
    DistroMirrorCatalog.DISTRO_DEBIAN_13, DistroMirrorCatalog.DISTRO_DEBIAN_12 -> "https://mirror.example.edu/debian"
    DistroMirrorCatalog.DISTRO_ARCH -> if (arch == "aarch64") {
        "https://mirror.example.edu/archlinuxarm"
    } else {
        "https://mirror.example.edu/archlinux"
    }
    else -> "https://mirror.example.edu/repo"
}
