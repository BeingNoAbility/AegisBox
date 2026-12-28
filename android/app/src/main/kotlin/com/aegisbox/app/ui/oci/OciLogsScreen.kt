package com.aegisbox.app.ui.oci

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors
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

    val displayedLogs = remember(logText, filterQuery, tailLines) {
        val baseLines = logText.lines()
        val filtered = if (filterQuery.isBlank()) {
            baseLines
        } else {
            baseLines.filter { it.contains(filterQuery, ignoreCase = true) }
        }
        val tailed = if (filtered.size > tailLines) filtered.takeLast(tailLines) else filtered
        tailed.joinToString("\n").ifBlank { "(no matching log lines)" }
    }

    LaunchedEffect(displayedLogs.length, autoScroll) {
        if (autoScroll) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle("$containerName · ${stringResource(R.string.oci_logs_title)}") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = AegisColors.OnSurface)
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.action_refresh), tint = AegisColors.Cyan)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Filter logs", fontSize = 12.sp) },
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
                        label = { Text("Tail $count", fontSize = 11.sp) },
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(AegisColors.TerminalBg, RoundedCornerShape(10.dp))
                    .border(1.dp, AegisColors.Border, RoundedCornerShape(10.dp))
                    .padding(10.dp)
                    .verticalScroll(scrollState),
            ) {
                Text(
                    text = displayedLogs,
                    color = Color(0xFFD1FAE5),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Container Logs", displayedLogs))
                    },
                ) {
                    Text(stringResource(R.string.action_copy), color = AegisColors.Cyan)
                }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    onClick = { safExportPicker.launch("${containerName}_${containerId}.log") },
                ) {
                    Text(stringResource(R.string.oci_logs_export), color = AegisColors.Emerald)
                }
            }
        }
    }
}
