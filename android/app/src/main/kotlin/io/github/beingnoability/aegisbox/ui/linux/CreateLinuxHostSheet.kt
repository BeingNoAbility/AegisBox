package io.github.beingnoability.aegisbox.ui.linux

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.DiskStorageStats
import io.github.beingnoability.aegisbox.core.DistroLocaleScripts
import io.github.beingnoability.aegisbox.core.DistroMirrorCatalog
import io.github.beingnoability.aegisbox.core.HostStorageSnapshot
import io.github.beingnoability.aegisbox.core.VaultManager
import io.github.beingnoability.aegisbox.core.VaultPaths
import io.github.beingnoability.aegisbox.ui.DistroMirrorSpeedUiState
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.DiskCapacitySelector
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import io.github.beingnoability.aegisbox.ui.theme.tabular

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateLinuxHostSheet(
    daemonConnected: Boolean,
    busy: Boolean,
    hostStorage: HostStorageSnapshot = HostStorageSnapshot(),
    deviceArch: String = VaultPaths.deviceArch(),
    defaultDistroMirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
    mirrorSpeedState: DistroMirrorSpeedUiState = DistroMirrorSpeedUiState(),
    onLoadCachedMirrorSpeeds: (String) -> Unit = {},
    onRunMirrorSpeedTest: (String, String) -> Unit = { _, _ -> },
    onCancelMirrorSpeedTest: () -> Unit = {},
    onDismiss: () -> Unit,
    onDeployDistro: (
        distroId: String,
        name: String,
        sizeGb: Int,
        desktopProfile: String,
        mirrorId: String,
        customMirrorUrl: String,
        sshEnabled: Boolean,
        guestLocale: String,
    ) -> Unit,
    onPickBackup: () -> Unit,
    onPickTarball: (name: String, sizeGb: Int, desktopProfile: String, guestLocale: String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val configLocales = LocalConfiguration.current.locales
    val effectiveLangTag = if (!configLocales.isEmpty) configLocales[0]?.toLanguageTag() else null
    val smartOfficialLocale = remember(effectiveLangTag) {
        DistroLocaleScripts.defaultLocaleForLanguageTag(effectiveLangTag)
    }
    var mode by remember { mutableIntStateOf(0) } // 0=Distro, 1=Backup, 2=Tarball
    var selectedDistroId by remember { mutableStateOf("ubuntu_24_04") }
    val selectedSpec = VaultManager.DISTRO_CATALOG.first { it.id == selectedDistroId }
    var customName by remember(selectedDistroId) { mutableStateOf(selectedSpec.defaultInstanceName) }
    var selectedMirrorId by remember(selectedDistroId) { mutableStateOf("") }
    var customMirrorUrl by remember(selectedDistroId) { mutableStateOf("") }
    var showMirrorSheet by remember { mutableStateOf(false) }
    var sshEnabled by remember { mutableStateOf(false) }
    var selectedGuestLocale by remember(smartOfficialLocale) { mutableStateOf(smartOfficialLocale) }
    var guestLocaleUserTouched by remember { mutableStateOf(false) }
    var tarName by remember { mutableStateOf("custom-linux") }
    var selectedDesktopProfile by remember { mutableStateOf(DesktopProfiles.DEFAULT_ID) }
    var sizeGb by remember(hostStorage.defaultLinuxDiskGb) { mutableIntStateOf(hostStorage.defaultLinuxDiskGb) }
    var diskSizeValid by remember(mode) { mutableStateOf(true) }

    if (showMirrorSheet) {
        DistroMirrorPickerSheet(
            distroId = selectedDistroId,
            arch = deviceArch,
            selectedMirrorId = selectedMirrorId,
            customMirrorUrl = customMirrorUrl,
            globalDefaultId = defaultDistroMirrorId,
            allowInheritDefault = true,
            allowCustomUrl = true,
            speedState = mirrorSpeedState,
            onLoadCached = { onLoadCachedMirrorSpeeds(selectedDistroId) },
            onRunSpeedTest = { custom -> onRunMirrorSpeedTest(selectedDistroId, custom) },
            onCancelSpeedTest = onCancelMirrorSpeedTest,
            onSelectMirror = { mId, custom ->
                selectedMirrorId = mId
                customMirrorUrl = custom
            },
            onDismiss = { showMirrorSheet = false },
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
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
            SingleLineTitle(stringResource(R.string.linux_create_sheet_title), fontSize = 18.sp)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val modes = listOf(
                    stringResource(R.string.linux_mode_distro),
                    stringResource(R.string.linux_mode_backup),
                    stringResource(R.string.linux_mode_tarball),
                )
                modes.forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = mode == idx,
                        onClick = {
                            mode = idx
                            if (!guestLocaleUserTouched) {
                                selectedGuestLocale = if (idx == 2) DistroLocaleScripts.LOCALE_EN else smartOfficialLocale
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                        icon = {},
                    ) {
                        Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            when (mode) {
                0 -> {
                    Text(stringResource(R.string.linux_deploy_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    VaultManager.DISTRO_CATALOG.forEach { spec ->
                        val active = spec.id == selectedDistroId
                        val descRes = UiMessageMapper.distroDescriptionRes(spec.id)
                        AegisCard(
                            containerColor = if (active) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainer,
                            onClick = { selectedDistroId = spec.id },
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
                                    if (active) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                    Text(
                                        spec.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    "~${spec.approxSizeMb} MB",
                                    style = MaterialTheme.typography.labelMedium.tabular(),
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = if (descRes != null) stringResource(descRes) else spec.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                    GroupedSettingsCard(containerColor = cs.surfaceContainer) {
                        val mirrorSummary = formatMirrorSummaryLabel(
                            distroId = selectedDistroId,
                            arch = deviceArch,
                            selectedMirrorId = selectedMirrorId,
                            customMirrorUrl = customMirrorUrl,
                            globalDefaultId = defaultDistroMirrorId,
                        )
                        DistroMirrorSummaryRow(
                            title = stringResource(R.string.mirror_row_title),
                            summary = mirrorSummary,
                            testTag = "create_linux_mirror_row",
                            onClick = { showMirrorSheet = true },
                        )
                        SettingsHairlineDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AegisSpacing.lg, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    stringResource(R.string.ssh_create_toggle_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = cs.onSurface,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    stringResource(R.string.ssh_create_toggle_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            Switch(
                                modifier = Modifier.testTag("create_linux_ssh_toggle"),
                                checked = sshEnabled,
                                onCheckedChange = { sshEnabled = it },
                                enabled = !busy,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        shape = RoundedCornerShape(AegisRadius.control),
                        label = { Text(stringResource(R.string.linux_instance_name)) },
                        colors = aegisTextFieldColors(),
                    )
                    DesktopProfileSegmentedPicker(
                        selectedProfile = selectedDesktopProfile,
                        onSelect = { selectedDesktopProfile = it },
                        testTagPrefix = "linux_de",
                    )
                    GuestLocaleCreateField(
                        selectedLocale = selectedGuestLocale,
                        enabled = !busy,
                        onSelect = {
                            selectedGuestLocale = it
                            guestLocaleUserTouched = true
                        },
                        testTagPrefix = "create_linux_locale",
                    )
                    DiskCapacitySelector(
                        sizeGb = sizeGb,
                        minGb = DiskStorageStats.LINUX_MIN_GB,
                        safeMaxGb = hostStorage.safeMaxLinuxGb,
                        hostAvailBytes = hostStorage.availBytes,
                        presets = listOf(16, 32, 64),
                        onSelectGb = { sizeGb = it },
                        testTagPrefix = "linux_disk",
                        onValidityChanged = { diskSizeValid = it },
                    )
                    Button(
                        onClick = {
                            onDeployDistro(
                                selectedDistroId,
                                customName,
                                sizeGb,
                                selectedDesktopProfile,
                                selectedMirrorId,
                                customMirrorUrl,
                                sshEnabled,
                                selectedGuestLocale,
                            )
                        },
                        enabled = daemonConnected && !busy && diskSizeValid,
                        modifier = Modifier.fillMaxWidth().testTag("linux_deploy_submit"),
                        shape = RoundedCornerShape(AegisRadius.control),
                    ) { Text(stringResource(R.string.linux_deploy_btn), fontWeight = FontWeight.SemiBold) }
                }
                1 -> {
                    Text(stringResource(R.string.linux_restore_hint), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    Button(
                        onClick = onPickBackup,
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AegisRadius.control),
                    ) { Text(stringResource(R.string.linux_restore_btn), fontWeight = FontWeight.SemiBold) }
                }
                else -> {
                    Text(stringResource(R.string.linux_tarball_hint), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    OutlinedTextField(
                        value = tarName,
                        onValueChange = { tarName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        shape = RoundedCornerShape(AegisRadius.control),
                        label = { Text(stringResource(R.string.linux_instance_name)) },
                        colors = aegisTextFieldColors(),
                    )
                    DesktopProfileSegmentedPicker(
                        selectedProfile = selectedDesktopProfile,
                        onSelect = { selectedDesktopProfile = it },
                        testTagPrefix = "tar_de",
                    )
                    GuestLocaleCreateField(
                        selectedLocale = selectedGuestLocale,
                        enabled = !busy,
                        onSelect = {
                            selectedGuestLocale = it
                            guestLocaleUserTouched = true
                        },
                        testTagPrefix = "create_tar_locale",
                    )
                    DiskCapacitySelector(
                        sizeGb = sizeGb,
                        minGb = DiskStorageStats.LINUX_MIN_GB,
                        safeMaxGb = hostStorage.safeMaxLinuxGb,
                        hostAvailBytes = hostStorage.availBytes,
                        presets = listOf(16, 32, 64),
                        onSelectGb = { sizeGb = it },
                        testTagPrefix = "tar_disk",
                        onValidityChanged = { diskSizeValid = it },
                    )
                    Button(
                        onClick = { onPickTarball(tarName, sizeGb, selectedDesktopProfile, selectedGuestLocale) },
                        enabled = daemonConnected && !busy && diskSizeValid,
                        modifier = Modifier.fillMaxWidth().testTag("linux_tarball_submit"),
                        shape = RoundedCornerShape(AegisRadius.control),
                    ) { Text(stringResource(R.string.linux_tarball_btn), fontWeight = FontWeight.SemiBold) }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuestLocaleSegmentedPicker(
    selectedLocale: String,
    enabled: Boolean = true,
    onSelect: (String) -> Unit,
    testTagPrefix: String = "guest_locale",
) {
    val cs = MaterialTheme.colorScheme
    val normalized = DistroLocaleScripts.normalizeLocale(selectedLocale)
    val options = listOf(
        Triple(DistroLocaleScripts.LOCALE_EN, stringResource(R.string.guest_locale_short_en), "${testTagPrefix}_en"),
        Triple(DistroLocaleScripts.LOCALE_ZH_CN, stringResource(R.string.guest_locale_short_zh), "${testTagPrefix}_zh_cn"),
    )
    val segColors = SegmentedButtonDefaults.colors(
        activeContainerColor = cs.secondaryContainer,
        activeContentColor = cs.onSecondaryContainer,
        inactiveContainerColor = cs.surfaceContainerLow,
        inactiveContentColor = cs.onSurfaceVariant,
        activeBorderColor = cs.outlineVariant,
        inactiveBorderColor = cs.outlineVariant,
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { idx, (code, label, tag) ->
            SegmentedButton(
                modifier = Modifier.testTag(tag),
                selected = normalized == code,
                onClick = { onSelect(code) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(idx, options.size),
                colors = segColors,
                icon = {},
            ) { Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun GuestLocaleCreateField(
    selectedLocale: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    testTagPrefix: String,
) {
    val normalized = DistroLocaleScripts.normalizeLocale(selectedLocale)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.guest_locale_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        GuestLocaleSegmentedPicker(normalized, enabled, onSelect, testTagPrefix)
        Text(
            text = normalized,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
