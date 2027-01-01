package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AegisUiState
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.workspace.DesktopAspectMode
import io.github.beingnoability.aegisbox.ui.workspace.DesktopCanvasOrientation
import io.github.beingnoability.aegisbox.ui.workspace.DesktopDisplayScale
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudActionId
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudPolicy
import io.github.beingnoability.aegisbox.ui.workspace.DesktopHudStyle
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DesktopDisplaySettingsScreen(
    state: AegisUiState,
    onBack: () -> Unit,
    onSetDesktopCanvasOrientation: (String) -> Unit = {},
    onSetDesktopAspectMode: (String) -> Unit = {},
    onSetDesktopDisplayScale: (String) -> Unit = {},
    onSetDesktopCutoutSafeArea: (Boolean) -> Unit = {},
    onSetDesktopFullscreenOrientation: (String) -> Unit = {},
    onSetDesktopAutoFullscreen: (Boolean) -> Unit = {},
    onSetDesktopKeepScreenOn: (Boolean) -> Unit = {},
    onSetDesktopHudStyle: (String) -> Unit = {},
    onToggleDesktopHudQuickAction: (String) -> Unit = {},
    onResetDesktopHudAnchor: () -> Unit = {},
    onResetDesktopHudQuickActions: () -> Unit = {},
    onShowMessage: (String) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val btnShape = RoundedCornerShape(AegisRadius.control)

    val selectedCanvas = DesktopCanvasOrientation.fromId(state.desktopCanvasOrientation)
    val selectedAspect = DesktopAspectMode.fromId(state.desktopAspectMode)
    val selectedScale = DesktopDisplayScale.fromId(state.desktopDisplayScale)
    val selectedFullscreenMode = DesktopOrientationMode.fromId(
        state.desktopFullscreenOrientation,
        DesktopOrientationMode.LANDSCAPE,
    )
    val selectedHudStyle = DesktopHudStyle.fromId(state.desktopHudStyle)
    val selectedActions = state.resolvedDesktopHudQuickActions().toSet()

    val canvasOptions = listOf(
        Triple(DesktopCanvasOrientation.LANDSCAPE, stringResource(R.string.settings_desktop_canvas_landscape), "settings_canvas_landscape"),
        Triple(DesktopCanvasOrientation.PORTRAIT, stringResource(R.string.settings_desktop_canvas_portrait), "settings_canvas_portrait"),
        Triple(DesktopCanvasOrientation.MATCH_WINDOW, stringResource(R.string.settings_desktop_canvas_window), "settings_canvas_window"),
    )
    val aspectOptions = listOf(
        Triple(DesktopAspectMode.AUTO_FIT, stringResource(R.string.desktop_aspect_auto_fit), "settings_aspect_auto"),
        Triple(DesktopAspectMode.FIXED_720P, stringResource(R.string.desktop_aspect_720p), "settings_aspect_720p"),
        Triple(DesktopAspectMode.FIXED_1080P, stringResource(R.string.desktop_aspect_1080p), "settings_aspect_1080p"),
    )
    val scaleOptions = listOf(
        Triple(DesktopDisplayScale.NATIVE_100, "100%", "settings_scale_100"),
        Triple(DesktopDisplayScale.COMFORT_125, "125%", "settings_scale_125"),
        Triple(DesktopDisplayScale.LARGE_150, "150%", "settings_scale_150"),
        Triple(DesktopDisplayScale.XLARGE_200, "200%", "settings_scale_200"),
    )
    val fullscreenOptions = listOf(
        Triple(DesktopOrientationMode.AUTO, stringResource(R.string.settings_desktop_fullscreen_orientation_auto), "settings_orientation_auto"),
        Triple(DesktopOrientationMode.LANDSCAPE, stringResource(R.string.settings_desktop_fullscreen_orientation_landscape), "settings_orientation_landscape"),
        Triple(DesktopOrientationMode.PORTRAIT, stringResource(R.string.settings_desktop_fullscreen_orientation_portrait), "settings_orientation_portrait"),
        Triple(DesktopOrientationMode.SENSOR, stringResource(R.string.settings_desktop_fullscreen_orientation_sensor), "settings_orientation_sensor"),
    )
    val hudStyleOptions = listOf(
        Triple(DesktopHudStyle.EDGE_TAB, stringResource(R.string.settings_hud_style_edge_tab), "settings_hud_style_edge_tab"),
        Triple(DesktopHudStyle.BALL, stringResource(R.string.settings_hud_style_ball), "settings_hud_style_ball"),
        Triple(DesktopHudStyle.HIDDEN, stringResource(R.string.settings_hud_style_hidden), "settings_hud_style_hidden"),
    )
    val hudChipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = cs.secondaryContainer,
        selectedLabelColor = cs.onSecondaryContainer,
        containerColor = cs.surfaceContainerLow,
        labelColor = cs.onSurfaceVariant,
    )
    val resetPosMsg = stringResource(R.string.settings_hud_position_reset_msg)

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.settings_desktop_display_title)) },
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
            // Card A — Canvas & Clarity
            GroupedSettingsCard(
                modifier = Modifier.testTag("settings_desktop_canvas_card"),
                title = stringResource(R.string.settings_section_canvas_clarity),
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
                    title = stringResource(R.string.desktop_aspect_mode_label),
                    options = aspectOptions,
                    selectedValue = selectedAspect,
                    onSelect = { onSetDesktopAspectMode(it.id) },
                )
                if (selectedAspect == DesktopAspectMode.AUTO_FIT) {
                    SettingsHairlineDivider()
                    DesktopDisplayChipSection(
                        title = stringResource(R.string.desktop_scale_label),
                        subtitle = stringResource(R.string.desktop_scale_desc),
                        options = scaleOptions,
                        selectedValue = selectedScale,
                        onSelect = { onSetDesktopDisplayScale(it.id) },
                    )
                }
                SettingsHairlineDivider()
                DesktopDisplaySwitchRow(
                    title = stringResource(R.string.settings_cutout_safe_title),
                    subtitle = stringResource(R.string.settings_cutout_safe_desc),
                    checked = state.desktopCutoutSafeArea,
                    switchTestTag = "settings_cutout_safe_switch",
                    onCheckedChange = onSetDesktopCutoutSafeArea,
                )
            }

            // Card B — Fullscreen & Screen
            GroupedSettingsCard(
                modifier = Modifier.testTag("settings_desktop_fullscreen_card"),
                title = stringResource(R.string.settings_section_fullscreen),
            ) {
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
                    title = stringResource(R.string.settings_desktop_keep_screen_on_title),
                    subtitle = stringResource(R.string.settings_desktop_keep_screen_on_desc),
                    checked = state.desktopKeepScreenOn,
                    switchTestTag = "settings_keep_screen_on_switch",
                    onCheckedChange = onSetDesktopKeepScreenOn,
                )
            }

            // Card C — Floating Controls
            GroupedSettingsCard(
                modifier = Modifier.testTag("settings_desktop_hud_card"),
                title = stringResource(R.string.settings_section_floating_hud),
            ) {
                DesktopDisplayChipSection(
                    title = stringResource(R.string.settings_hud_style_label),
                    subtitle = stringResource(R.string.settings_hud_style_desc),
                    options = hudStyleOptions,
                    selectedValue = selectedHudStyle,
                    onSelect = { onSetDesktopHudStyle(it.id) },
                )
                SettingsHairlineDivider()
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_hud_quick_actions_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DesktopHudActionId.entries.forEach { action ->
                            val isSelected = action in selectedActions
                            val canToggle = if (isSelected) {
                                selectedActions.size > DesktopHudPolicy.MIN_PINNED_ACTIONS
                            } else {
                                selectedActions.size < DesktopHudPolicy.MAX_PINNED_ACTIONS
                            }
                            val tag = "settings_hud_action_${action.id}"
                            FilterChip(
                                modifier = Modifier.testTag(tag),
                                selected = isSelected,
                                enabled = canToggle,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onToggleDesktopHudQuickAction(action.id)
                                },
                                colors = hudChipColors,
                                label = {
                                    Text(
                                        text = hudActionLabel(action),
                                        modifier = Modifier.testTag("${tag}_label"),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            R.string.settings_hud_quick_actions_desc,
                            DesktopHudPolicy.MIN_PINNED_ACTIONS,
                            DesktopHudPolicy.MAX_PINNED_ACTIONS,
                            selectedActions.size,
                        ),
                        modifier = Modifier.testTag("settings_hud_quick_actions_count"),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                SettingsHairlineDivider()
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier.testTag("settings_hud_reset_pos_btn"),
                        onClick = {
                            onResetDesktopHudAnchor()
                            onShowMessage(resetPosMsg)
                        },
                        shape = btnShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_hud_reset_position),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        modifier = Modifier.testTag("settings_hud_reset_actions_btn"),
                        onClick = onResetDesktopHudQuickActions,
                        shape = btnShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_hud_reset_actions),
                            fontSize = 12.sp,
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

@Composable
private fun hudActionLabel(action: DesktopHudActionId): String = when (action) {
    DesktopHudActionId.FULLSCREEN -> stringResource(R.string.workspace_fullscreen_enter)
    DesktopHudActionId.ROTATE -> stringResource(R.string.desktop_ctrl_rotate_canvas)
    DesktopHudActionId.INPUT_MODE -> stringResource(R.string.workspace_trackpad_mode)
    DesktopHudActionId.KEYBOARD -> stringResource(R.string.workspace_keyboard)
    DesktopHudActionId.EXTRA_KEYS -> stringResource(R.string.desktop_hud_extra_keys)
    DesktopHudActionId.PASTE -> stringResource(R.string.workspace_paste)
    DesktopHudActionId.CLIPBOARD_SYNC -> stringResource(R.string.desktop_hud_clipboard_sync)
    DesktopHudActionId.SEND_FILE -> stringResource(R.string.desktop_hud_exchange_send)
    DesktopHudActionId.EXPORT_FILE -> stringResource(R.string.desktop_hud_exchange_export)
    DesktopHudActionId.FPS -> stringResource(R.string.workspace_fps_show)
}
