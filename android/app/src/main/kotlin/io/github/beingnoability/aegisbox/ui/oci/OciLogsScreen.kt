package io.github.beingnoability.aegisbox.ui.oci

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OciLogsScreen(
    containerId: Int,
    containerName: String,
    logText: String,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onExportLog: (Uri) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val context = LocalContext.current
    var autoScroll by remember { mutableStateOf(true) }
    var autoRefresh by remember { mutableStateOf(true) }
    var tailLines by remember { mutableIntStateOf(200) }
    var filterQuery by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    val safExportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) onExportLog(uri)
    }

    LaunchedEffect(containerId, autoRefresh) {
        onRefresh()
        while (autoRefresh) {
            delay(2000L)
            onRefresh()
        }
    }

    val emptyPlaceholder = stringResource(R.string.oci_logs_empty)
    val noMatchPlaceholder = stringResource(R.string.oci_logs_no_match)
    val displayedLogs = remember(logText, filterQuery, tailLines, emptyPlaceholder, noMatchPlaceholder) {
        if (logText.isBlank()) {
            emptyPlaceholder
        } else {
            val baseLines = logText.lines()
            val filtered = if (filterQuery.isBlank()) baseLines else baseLines.filter { it.contains(filterQuery, ignoreCase = true) }
            val tailed = if (filtered.size > tailLines) filtered.takeLast(tailLines) else filtered
            tailed.joinToString("\n").ifBlank { noMatchPlaceholder }
        }
    }

    LaunchedEffect(displayedLogs.length, autoScroll) {
        if (autoScroll) scrollState.animateScrollTo(scrollState.maxValue)
    }

    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    Scaffold(
        containerColor = cs.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle("$containerName · ${stringResource(R.string.oci_logs_title)}") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.action_refresh), tint = cs.onSurfaceVariant)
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
                .padding(AegisSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = btnShape,
                label = { Text(stringResource(R.string.oci_logs_filter_label), fontSize = 12.sp) },
                colors = aegisTextFieldColors(),
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = autoScroll,
                    onClick = { autoScroll = !autoScroll },
                    label = { Text(stringResource(R.string.oci_logs_auto_scroll), fontSize = 11.sp) },
                )
                FilterChip(
                    selected = autoRefresh,
                    onClick = { autoRefresh = !autoRefresh },
                    label = { Text(stringResource(R.string.oci_logs_auto_refresh), fontSize = 11.sp) },
                )
                listOf(50, 200, 500).forEach { count ->
                    FilterChip(
                        selected = tailLines == count,
                        onClick = { tailLines = count },
                        label = { Text(stringResource(R.string.oci_logs_tail_chip, count), fontSize = 11.sp) },
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(semantic.terminalCanvas, RoundedCornerShape(AegisRadius.control))
                    .padding(12.dp)
                    .verticalScroll(scrollState),
            ) {
                Text(
                    text = displayedLogs,
                    color = semantic.terminalInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(vertical = 8.dp),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Container Logs", displayedLogs))
                    },
                ) { Text(stringResource(R.string.action_copy)) }
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(vertical = 8.dp),
                    onClick = { safExportPicker.launch("${containerName}_${containerId}.log") },
                ) { Text(stringResource(R.string.oci_logs_export)) }
            }
        }
    }
}
