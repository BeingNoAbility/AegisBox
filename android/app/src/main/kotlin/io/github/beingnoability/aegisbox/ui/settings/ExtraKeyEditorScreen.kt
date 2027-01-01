package io.github.beingnoability.aegisbox.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.components.GroupedSettingsCard
import io.github.beingnoability.aegisbox.ui.components.SettingsHairlineDivider
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import io.github.beingnoability.aegisbox.ui.theme.tabular
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyDefaults
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyId
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyLayoutConfig
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeyPreset
import io.github.beingnoability.aegisbox.ui.workspace.ExtraKeySlot
import io.github.beingnoability.aegisbox.ui.workspace.exportExtraKeyLayoutJson

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ExtraKeyEditorScreen(
    initialTarget: String = "terminal",
    terminalLayout: ExtraKeyLayoutConfig,
    desktopLayout: ExtraKeyLayoutConfig,
    shareLayout: Boolean,
    onBack: () -> Unit,
    onSaveLayout: (target: String, layout: ExtraKeyLayoutConfig) -> Unit,
    onSaveRawJson: (target: String, rawJson: String) -> Result<ExtraKeyLayoutConfig>,
    onSetShareLayout: (Boolean) -> Unit,
    onResetDefault: (target: String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { keyboardController?.hide() }
    var target by remember(initialTarget) { mutableStateOf(if (initialTarget == "desktop") "desktop" else "terminal") }
    val effectiveTarget = if (shareLayout) "terminal" else target
    val activeLayout = if (effectiveTarget == "desktop") desktopLayout else terminalLayout

    var editingCell by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var jsonExpanded by remember { mutableStateOf(false) }
    var jsonDraft by remember(effectiveTarget, activeLayout) { mutableStateOf(exportExtraKeyLayoutJson(activeLayout)) }
    var jsonError by remember { mutableStateOf<String?>(null) }
    var jsonAppliedMsg by remember { mutableStateOf(false) }

    LaunchedEffect(activeLayout, effectiveTarget) {
        jsonDraft = exportExtraKeyLayoutJson(activeLayout)
        jsonError = null
    }

    editingCell?.let { (rowIdx, colIdx) ->
        val row = activeLayout.rows.getOrNull(rowIdx)
        val slot = row?.getOrNull(colIdx)
        if (row != null && slot != null) {
            ExtraKeyPickerDialog(
                initialSlot = slot,
                canRemoveSlot = row.size > ExtraKeyDefaults.MIN_KEYS_PER_ROW,
                onConfirm = { updatedSlot ->
                    val nextRows = activeLayout.rows.mapIndexed { r, list ->
                        if (r != rowIdx) list else list.mapIndexed { c, cur -> if (c == colIdx) updatedSlot else cur }
                    }
                    onSaveLayout(effectiveTarget, ExtraKeyLayoutConfig(nextRows))
                    editingCell = null
                },
                onRemoveSlot = {
                    val nextRows = activeLayout.rows.mapIndexed { r, list ->
                        if (r != rowIdx) list else list.filterIndexed { c, _ -> c != colIdx }
                    }
                    onSaveLayout(effectiveTarget, ExtraKeyLayoutConfig(nextRows))
                    editingCell = null
                },
                onDismiss = { editingCell = null },
            )
        }
    }

    val segColors = SegmentedButtonDefaults.colors(
        activeContainerColor = cs.secondaryContainer,
        activeContentColor = cs.onSecondaryContainer,
        inactiveContainerColor = cs.surfaceContainerLow,
        inactiveContentColor = cs.onSurfaceVariant,
        activeBorderColor = cs.outlineVariant,
        inactiveBorderColor = cs.outlineVariant,
    )
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.extra_keys_editor_title)) },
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
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AegisSpacing.lg),
        ) {
            // 1. Target workspace & share switch
            GroupedSettingsCard(title = stringResource(R.string.extra_keys_target_section)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        val items = listOf(
                            "terminal" to stringResource(R.string.workspace_terminal),
                            "desktop" to stringResource(R.string.workspace_desktop),
                        )
                        items.forEachIndexed { idx, (id, label) ->
                            SegmentedButton(
                                modifier = Modifier.testTag("extra_keys_target_$id"),
                                selected = effectiveTarget == id,
                                enabled = !shareLayout,
                                onClick = { target = id },
                                shape = SegmentedButtonDefaults.itemShape(idx, items.size),
                                colors = segColors,
                                icon = {},
                            ) {
                                Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.extra_keys_share_title),
                                style = MaterialTheme.typography.bodyLarge,
                                color = cs.onSurface,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = stringResource(R.string.extra_keys_share_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = shareLayout,
                            onCheckedChange = onSetShareLayout,
                            modifier = Modifier.testTag("extra_keys_share_switch"),
                        )
                    }
                }
            }

            // 2. Presets
            GroupedSettingsCard(title = stringResource(R.string.extra_keys_presets_title)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val presetLabels = listOf(
                        ExtraKeyPreset.COMPACT_1ROW to stringResource(R.string.extra_keys_preset_compact),
                        ExtraKeyPreset.DEV_2ROW to stringResource(R.string.extra_keys_preset_dev),
                        ExtraKeyPreset.DESKTOP_2ROW to stringResource(R.string.extra_keys_preset_desktop),
                        ExtraKeyPreset.FULL_3ROW to stringResource(R.string.extra_keys_preset_full),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        presetLabels.forEach { (preset, label) ->
                            val selected = activeLayout == preset.config
                            OutlinedButton(
                                onClick = { onSaveLayout(effectiveTarget, preset.config) },
                                modifier = Modifier.testTag("extra_keys_preset_${preset.id}"),
                                shape = btnShape,
                                border = BorderStroke(0.75.dp, if (selected) cs.primary else cs.outlineVariant),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = if (selected) cs.primary else cs.surfaceContainer,
                                    contentColor = if (selected) cs.onPrimary else cs.onSurface,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(label, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                            }
                        }
                    }
                }
            }

            // 3. Visual Grid Editor (1..3 rows, tap cell to pick primary & swipe-up)
            GroupedSettingsCard(title = stringResource(R.string.extra_keys_grid_title)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.extra_keys_rows_count, activeLayout.rows.size),
                            style = MaterialTheme.typography.bodyMedium.tabular(),
                            color = cs.onSurface,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = {
                                    if (activeLayout.rows.size > ExtraKeyDefaults.MIN_ROWS) {
                                        onSaveLayout(effectiveTarget, ExtraKeyLayoutConfig(activeLayout.rows.dropLast(1)))
                                    }
                                },
                                enabled = activeLayout.rows.size > ExtraKeyDefaults.MIN_ROWS,
                                modifier = Modifier.testTag("extra_keys_row_dec"),
                                shape = btnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Icon(Icons.Rounded.Remove, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            OutlinedButton(
                                onClick = {
                                    if (activeLayout.rows.size < ExtraKeyDefaults.MAX_ROWS) {
                                        val newRow = listOf(
                                            ExtraKeySlot(ExtraKeyId.ESC), ExtraKeySlot(ExtraKeyId.TAB),
                                            ExtraKeySlot(ExtraKeyId.CTRL), ExtraKeySlot(ExtraKeyId.ALT),
                                        )
                                        onSaveLayout(effectiveTarget, ExtraKeyLayoutConfig(activeLayout.rows + listOf(newRow)))
                                    }
                                },
                                enabled = activeLayout.rows.size < ExtraKeyDefaults.MAX_ROWS,
                                modifier = Modifier.testTag("extra_keys_row_inc"),
                                shape = btnShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        }
                    }

                    Text(
                        text = stringResource(R.string.extra_keys_grid_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )

                    activeLayout.rows.forEachIndexed { rowIdx, rowSlots ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .horizontalScroll(rememberScrollState())
                                .testTag("editor_row_$rowIdx"),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            rowSlots.forEachIndexed { colIdx, slot ->
                                val cellShape = RoundedCornerShape(7.dp)
                                Box(
                                    modifier = Modifier
                                        .width(46.dp)
                                        .height(40.dp)
                                        .clip(cellShape)
                                        .background(cs.surfaceContainer, cellShape)
                                        .border(0.75.dp, cs.outlineVariant, cellShape)
                                        .clickable { editingCell = rowIdx to colIdx }
                                        .testTag("editor_cell_${rowIdx}_${colIdx}"),
                                ) {
                                    slot.swipeUp?.let { sec ->
                                        Text(
                                            text = sec.label,
                                            color = cs.onSurfaceVariant.copy(alpha = 0.72f),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 8.sp,
                                            lineHeight = 9.sp,
                                            maxLines = 1,
                                            modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 3.dp),
                                        )
                                    }
                                    Text(
                                        text = slot.primary.label,
                                        color = cs.onSurface,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = if (slot.primary.label.length >= 4) 10.sp else 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 2.dp),
                                    )
                                }
                            }
                            if (rowSlots.size < ExtraKeyDefaults.MAX_KEYS_PER_ROW) {
                                IconButton(
                                    onClick = {
                                        val nextRows = activeLayout.rows.mapIndexed { r, list ->
                                            if (r != rowIdx) list else list + ExtraKeySlot(ExtraKeyId.SLASH)
                                        }
                                        onSaveLayout(effectiveTarget, ExtraKeyLayoutConfig(nextRows))
                                    },
                                    modifier = Modifier.size(32.dp).testTag("editor_add_slot_$rowIdx"),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.action_add), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        OutlinedButton(
                            onClick = { onResetDefault(effectiveTarget) },
                            modifier = Modifier.testTag("extra_keys_reset_btn"),
                            shape = btnShape,
                        ) {
                            Text(stringResource(R.string.extra_keys_reset_default), fontSize = 12.sp)
                        }
                    }
                }
            }

            // 4. Collapsible Advanced JSON section (<= 16 KiB strict validation)
            GroupedSettingsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { jsonExpanded = !jsonExpanded }
                        .padding(horizontal = 14.dp, vertical = 13.dp)
                        .testTag("extra_keys_json_toggle"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.extra_keys_advanced_json),
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface,
                    )
                    Icon(
                        imageVector = if (jsonExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                    )
                }
                if (jsonExpanded) {
                    SettingsHairlineDivider()
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = stringResource(R.string.extra_keys_json_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = jsonDraft,
                            onValueChange = {
                                jsonDraft = it
                                jsonError = null
                                jsonAppliedMsg = false
                            },
                            modifier = Modifier.fillMaxWidth().testTag("extra_keys_json_input"),
                            minLines = 6,
                            maxLines = 14,
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            colors = aegisTextFieldColors(),
                            shape = btnShape,
                        )
                        jsonError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.error,
                                modifier = Modifier.testTag("extra_keys_json_error"),
                            )
                        }
                        if (jsonAppliedMsg) {
                            Text(
                                text = stringResource(R.string.extra_keys_json_applied),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.primary,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("AegisBox Extra Keys", jsonDraft))
                                },
                                shape = btnShape,
                                colors = tonalColors,
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                Text(" " + stringResource(R.string.action_copy), fontSize = 12.sp)
                            }
                            Button(
                                onClick = {
                                    val res = onSaveRawJson(effectiveTarget, jsonDraft)
                                    res.onSuccess {
                                        jsonError = null
                                        jsonAppliedMsg = true
                                    }.onFailure { e ->
                                        jsonError = e.message ?: "Invalid JSON"
                                        jsonAppliedMsg = false
                                    }
                                },
                                modifier = Modifier.testTag("extra_keys_json_apply"),
                                shape = btnShape,
                            ) {
                                Text(stringResource(R.string.extra_keys_json_apply), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
