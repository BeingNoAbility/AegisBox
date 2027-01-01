package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode

@Composable
internal fun DesktopDisplaySettingsCard(
    state: AegisUiState,
    onSetDesktopCanvasOrientation: (String) -> Unit,
    onSetDesktopFullscreenOrientation: (String) -> Unit,
    onSetDesktopAutoFullscreen: (Boolean) -> Unit,
    onSetDesktopCutoutSafeArea: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedCanvas = DesktopCanvasOrientation.fromId(state.desktopCanvasOrientation)
    val selectedFullscreenMode = DesktopOrientationMode.fromId(
        state.desktopFullscreenOrientation,
        DesktopOrientationMode.LANDSCAPE,
    )
    val canvasOptions = listOf(
        Triple(DesktopCanvasOrientation.LANDSCAPE, stringResource(R.string.settings_desktop_canvas_landscape), "settings_canvas_landscape"),
        Triple(DesktopCanvasOrientation.PORTRAIT, stringResource(R.string.settings_desktop_canvas_portrait), "settings_canvas_portrait"),
        Triple(DesktopCanvasOrientation.MATCH_WINDOW, stringResource(R.string.settings_desktop_canvas_window), "settings_canvas_window"),
    )
    val fullscreenOptions = listOf(
        Triple(DesktopOrientationMode.AUTO, stringResource(R.string.settings_desktop_fullscreen_orientation_auto), "settings_orientation_auto"),
        Triple(DesktopOrientationMode.LANDSCAPE, stringResource(R.string.settings_desktop_fullscreen_orientation_landscape), "settings_orientation_landscape"),
        Triple(DesktopOrientationMode.PORTRAIT, stringResource(R.string.settings_desktop_fullscreen_orientation_portrait), "settings_orientation_portrait"),
        Triple(DesktopOrientationMode.SENSOR, stringResource(R.string.settings_desktop_fullscreen_orientation_sensor), "settings_orientation_sensor"),
    )

    GroupedSettingsCard(
        modifier = modifier.testTag("settings_desktop_display_card"),
        title = stringResource(R.string.settings_desktop_display_title),
    ) {
        DesktopDisplayChipSection(
            title = stringResource(R.string.settings_desktop_canvas_label),
            subtitle = stringResource(R.string.settings_desktop_canvas_desc),
            options = canvasOptions,
            selectedValue = selectedCanvas,
            onSelect = { onSetDesktopCanvasOrientation(it.id) },
        )
        SettingsHairlineDivider()
        DesktopDisplayChipSection(
            title = stringResource(R.string.settings_desktop_fullscreen_orientation_label),
            subtitle = stringResource(R.string.settings_desktop_fullscreen_orientation_desc),
            options = fullscreenOptions,
            selectedValue = selectedFullscreenMode,
            onSelect = { onSetDesktopFullscreenOrientation(it.id) },
        )
        SettingsHairlineDivider()
        DesktopDisplaySwitchRow(
            title = stringResource(R.string.settings_auto_fullscreen_title),
            subtitle = stringResource(R.string.settings_auto_fullscreen_desc),
            checked = state.desktopAutoFullscreen,
            switchTestTag = "settings_auto_fullscreen_switch",
            onCheckedChange = onSetDesktopAutoFullscreen,
        )
        SettingsHairlineDivider()
        DesktopDisplaySwitchRow(
            title = stringResource(R.string.settings_cutout_safe_title),
            subtitle = stringResource(R.string.settings_cutout_safe_desc),
            checked = state.desktopCutoutSafeArea,
            switchTestTag = "settings_cutout_safe_switch",
            onCheckedChange = onSetDesktopCutoutSafeArea,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> DesktopDisplayChipSection(
    title: String,
    subtitle: String? = null,
    options: List<Triple<T, String, String>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = cs.secondaryContainer,
        selectedLabelColor = cs.onSecondaryContainer,
        containerColor = cs.surfaceContainerLow,
        labelColor = cs.onSurfaceVariant,
    )
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (value, label, tag) ->
                FilterChip(
                    modifier = Modifier.testTag(tag),
                    selected = selectedValue == value,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(value)
                    },
                    colors = chipColors,
                    label = {
                        Text(
                            text = label,
                            modifier = Modifier.testTag("${tag}_label"),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun DesktopDisplaySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    switchTestTag: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        Switch(modifier = Modifier.testTag(switchTestTag), checked = checked, onCheckedChange = onCheckedChange)
    }
}
