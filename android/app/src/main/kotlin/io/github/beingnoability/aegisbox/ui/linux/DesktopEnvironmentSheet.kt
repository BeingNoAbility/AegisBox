package io.github.beingnoability.aegisbox.ui.linux

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.ui.DesktopUiState
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

/**
 * Compact 3-tier segmented picker used inside [CreateLinuxHostSheet].
 * Saves only the preferred desktop profile — never slows down rootfs creation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopProfileSegmentedPicker(
    selectedProfile: String,
    onSelect: (String) -> Unit,
    testTagPrefix: String = "create_de",
) {
    val cs = MaterialTheme.colorScheme
    val normalized = DesktopProfiles.normalizeId(selectedProfile)
    val spec = DesktopProfiles.specFor(normalized)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.de_section_label),
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurface,
            )
            Text(
                text = stringResource(R.string.de_meta_size_ram, spec.approxDownloadMb, spec.approxRamMb),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = cs.onSurfaceVariant,
            )
        }
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            DesktopProfiles.ALL.forEachIndexed { idx, item ->
                SegmentedButton(
                    modifier = Modifier.testTag("${testTagPrefix}_${item.id}"),
                    selected = normalized == item.id,
                    onClick = { onSelect(item.id) },
                    shape = SegmentedButtonDefaults.itemShape(idx, DesktopProfiles.ALL.size),
                ) {
                    Text(
                        text = UiMessageMapper.desktopProfileShortName(item.id).asString(),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Text(
            text = UiMessageMapper.desktopProfileName(normalized).asString(),
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurface,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.testTag("${testTagPrefix}_selected_full_name"),
        )
        Text(
            text = stringResource(UiMessageMapper.desktopProfileDescRes(normalized)) +
                "\n" + stringResource(R.string.de_create_hint),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
    }
}

/**
 * Calm Precision sheet for inspecting, installing, and switching per-instance desktop environments
 * (`openbox`, `xfce`, `lxqt`) with live `ExecStream` progress, collapsible logs, and cancellation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesktopEnvironmentSheet(
    cfg: InstanceConfig,
    running: Boolean,
    isFrozen: Boolean = false,
    daemonConnected: Boolean,
    busy: Boolean,
    desktop: DesktopUiState,
    onProbe: () -> Unit,
    onSaveDefaultOnly: (String) -> Unit,
    onInstallOrSwitch: (profileId: String, openDesktopAfter: Boolean) -> Unit,
    onCancelInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val currentProfile = DesktopProfiles.normalizeId(cfg.desktopProfile)
    var selectedProfile by remember(cfg.id, currentProfile) { mutableStateOf(currentProfile) }
    var showLogs by remember { mutableStateOf(false) }

    val installed = desktop.installedDesktopProfilesByInstance[cfg.id].orEmpty()
    val guestFreeMb = desktop.guestFreeMbByInstance[cfg.id]
    val isInstallingThis = desktop.desktopInstallInstanceId == cfg.id
    val isProbingThis = desktop.probingDesktopInstanceId == cfg.id
    val instanceError = desktop.desktopInstallErrorByInstance[cfg.id]
    val instanceLogs = desktop.desktopInstallLogsByInstance[cfg.id].orEmpty()
    val installingNow by rememberUpdatedState(isInstallingThis)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target -> target != SheetValue.Hidden || !installingNow },
    )

    // Probe strictly on actively Running (non-Frozen) instances to prevent deadlocking frozen cgroups
    LaunchedEffect(cfg.id, running, isFrozen, daemonConnected) {
        if (running && !isFrozen && daemonConnected) onProbe()
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isInstallingThis) onDismiss() },
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !isInstallingThis),
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SingleLineTitle(stringResource(R.string.de_sheet_title), fontSize = 18.sp)
            Text(
                text = stringResource(R.string.de_sheet_subtitle, cfg.name),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
            if (isFrozen) {
                Text(
                    text = stringResource(R.string.de_sheet_frozen_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.statusPaused,
                )
            } else if (!running) {
                Text(
                    text = stringResource(R.string.de_sheet_stopped_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.statusPaused,
                )
            } else if (isProbingThis) {
                Text(
                    text = stringResource(R.string.de_probing),
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            } else if (guestFreeMb != null && guestFreeMb > 0L) {
                Text(
                    text = stringResource(R.string.de_guest_free_fmt, guestFreeMb),
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = cs.onSurfaceVariant,
                )
            }

            DesktopProfiles.ALL.forEach { spec ->
                val isSelected = selectedProfile == spec.id
                val isCurrent = currentProfile == spec.id
                val isInstalled = spec.id in installed
                AegisCard(
                    modifier = Modifier.testTag("de_option_${spec.id}"),
                    containerColor = if (isSelected) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                    onClick = if (!isInstallingThis) ({ selectedProfile = spec.id }) else null,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Text(
                                text = UiMessageMapper.desktopProfileName(spec.id).asString(),
                                style = MaterialTheme.typography.titleSmall,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (isCurrent) {
                                StatusPill(text = stringResource(R.string.de_badge_current), color = cs.primary)
                            }
                            if (isInstalled) {
                                StatusPill(text = stringResource(R.string.de_badge_installed), color = semantic.statusRunning)
                            }
                        }
                    }
                    Text(
                        text = stringResource(UiMessageMapper.desktopProfileDescRes(spec.id)),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.de_meta_size_ram, spec.approxDownloadMb, spec.approxRamMb),
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            if (!cfg.hasCheckpoint && !isInstallingThis) {
                Text(
                    text = stringResource(R.string.de_sheet_checkpoint_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }

            if (isInstallingThis) {
                AegisCard(
                    modifier = Modifier.testTag("de_sheet_progress_card"),
                    containerColor = cs.surfaceContainer,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = UiMessageMapper.desktopInstallStageLabel(
                                desktop.desktopInstallStage,
                                desktop.desktopInstallPkgCount,
                            ).asString(),
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).testTag("de_sheet_stage_title"),
                        )
                        Text(
                            text = "${(desktop.desktopInstallProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = cs.onSurfaceVariant,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { desktop.desktopInstallProgress.coerceIn(0.05f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(AegisRadius.pill)),
                        color = cs.primary,
                        trackColor = cs.outlineVariant.copy(alpha = 0.35f),
                        drawStopIndicator = {},
                        gapSize = 0.dp,
                    )
                    if (desktop.desktopInstallDetail.isNotBlank()) {
                        Text(
                            text = desktop.desktopInstallDetail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (showLogs && desktop.desktopInstallLogs.isNotEmpty()) {
                        val installLogScroll = rememberScrollState()
                        LaunchedEffect(desktop.desktopInstallLogs.lastOrNull(), installLogScroll.maxValue) {
                            installLogScroll.scrollTo(installLogScroll.maxValue)
                        }
                        Text(
                            text = desktop.desktopInstallLogs.takeLast(16).joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = semantic.terminalInk,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 140.dp)
                                .clip(RoundedCornerShape(AegisRadius.control))
                                .background(semantic.terminalCanvas)
                                .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.control))
                                .verticalScroll(installLogScroll)
                                .padding(8.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (desktop.desktopInstallLogs.isNotEmpty()) {
                            TextButton(
                                onClick = { showLogs = !showLogs },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(stringResource(if (showLogs) R.string.de_details_hide else R.string.de_details_show))
                            }
                        } else {
                            Spacer(Modifier.height(1.dp))
                        }
                        if (desktop.desktopInstallCancellable) {
                            OutlinedButton(
                                modifier = Modifier.testTag("de_sheet_cancel_btn"),
                                onClick = onCancelInstall,
                                shape = RoundedCornerShape(AegisRadius.control),
                                border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(stringResource(R.string.action_cancel), color = cs.error)
                            }
                        }
                    }
                }
            } else {
                instanceError?.asString()?.takeIf { it.isNotBlank() }?.let { errText ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = errText,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.error,
                            modifier = Modifier.testTag("de_sheet_error_text"),
                        )
                        if (instanceLogs.isNotEmpty()) {
                            TextButton(
                                modifier = Modifier.testTag("de_sheet_error_logs_toggle"),
                                onClick = { showLogs = !showLogs },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Text(stringResource(if (showLogs) R.string.de_details_hide else R.string.de_details_show))
                            }
                            if (showLogs) {
                                val errorLogScroll = rememberScrollState()
                                LaunchedEffect(instanceLogs.lastOrNull(), errorLogScroll.maxValue) {
                                    errorLogScroll.scrollTo(errorLogScroll.maxValue)
                                }
                                Text(
                                    text = instanceLogs.takeLast(16).joinToString("\n"),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = semantic.terminalInk,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 140.dp)
                                        .clip(RoundedCornerShape(AegisRadius.control))
                                        .background(semantic.terminalCanvas)
                                        .border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.control))
                                        .verticalScroll(errorLogScroll)
                                        .padding(8.dp),
                                )
                            }
                        }
                    }
                }

                val shortLabel = UiMessageMapper.desktopProfileShortName(selectedProfile).asString()
                val selectedInstalled = selectedProfile in installed
                val primaryLabel = when {
                    isFrozen -> stringResource(R.string.de_cta_resume_and_install, shortLabel)
                    !running -> stringResource(R.string.de_cta_start_and_install, shortLabel)
                    selectedInstalled && selectedProfile == currentProfile -> stringResource(R.string.de_cta_open_desktop)
                    selectedInstalled -> stringResource(R.string.de_cta_switch_now, shortLabel)
                    else -> stringResource(R.string.de_cta_install_and_use, shortLabel)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if ((!running || isFrozen) && selectedProfile != currentProfile) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f).testTag("de_sheet_save_default_btn"),
                            onClick = {
                                onSaveDefaultOnly(selectedProfile)
                                onDismiss()
                            },
                            enabled = !busy,
                            shape = RoundedCornerShape(AegisRadius.control),
                        ) {
                            Text(
                                stringResource(R.string.de_cta_set_default_only),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Button(
                        modifier = Modifier.weight(1f).testTag("de_sheet_primary_btn"),
                        onClick = { onInstallOrSwitch(selectedProfile, true) },
                        enabled = daemonConnected && !busy,
                        shape = RoundedCornerShape(AegisRadius.control),
                    ) {
                        Text(
                            text = primaryLabel,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
