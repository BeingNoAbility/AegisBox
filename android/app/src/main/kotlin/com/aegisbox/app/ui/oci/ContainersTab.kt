package com.aegisbox.app.ui.oci

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.OciContainerConfig
import com.aegisbox.app.core.OciImageRecord
import com.aegisbox.app.core.OciPortConfig
import com.aegisbox.app.ui.AegisUiState
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.EmptyStateCard
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.theme.AegisColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContainersTab(
    state: AegisUiState,
    onOpenCompose: () -> Unit,
    onOpenRegistries: () -> Unit,
    onCancelComposeDeploy: () -> Unit,
    onPullImage: (String) -> Unit,
    onImportArchive: (Uri) -> Unit,
    onCreateVolume: (String, Int) -> Unit,
    onStartPod: (String) -> Unit,
    onStopPod: (String) -> Unit,
    onDeletePod: (String) -> Unit,
    onRunImage: (OciImageRecord) -> Unit,
    onDeleteImage: (String) -> Unit,
    onDeleteVolume: (String) -> Unit,
    onStartContainer: (OciContainerConfig) -> Unit,
    onRestartContainer: (OciContainerConfig) -> Unit,
    onStopContainer: (Int) -> Unit,
    onOpenContainerDetail: (Int) -> Unit,
    onEditContainer: (OciContainerConfig) -> Unit,
    onTrimContainer: (Int) -> Unit,
    onViewLogs: (Int) -> Unit,
    onShell: (Int) -> Unit,
    onDeleteContainer: (Int) -> Unit,
    initialSegment: Int = 0,
) {
    val context = LocalContext.current
    var segment by remember { mutableIntStateOf(initialSegment) }
    var showPullDialog by remember { mutableStateOf(false) }
    var showCreateVolDialog by remember { mutableStateOf(false) }

    val safArchivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportArchive(uri)
    }

    if (showPullDialog) {
        PullOciImageDialog(
            onDismiss = { showPullDialog = false },
            onPull = { ref ->
                showPullDialog = false
                onPullImage(ref)
            },
        )
    }
    if (showCreateVolDialog) {
        CreateVolumeDialog(
            onDismiss = { showCreateVolDialog = false },
            onCreate = { name, sizeGb ->
                showCreateVolDialog = false
                onCreateVolume(name, sizeGb)
            },
        )
    }

    val openPortInBrowser: (OciPortConfig) -> Unit = { port ->
        if (port.protocol.equals("tcp", ignoreCase = true)) {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${port.hostPort}"))
                context.startActivity(intent)
            }
        }
    }

    val probe = state.probeJson
    val showProxyFallback = probe != null && !(probe.optBoolean("has_netns_tun", false) && state.netRelayActive)
    val allPodIds = remember(state.ociPods, state.livePods) {
        (state.ociPods.map { it.podId } + state.livePods.keys).distinct()
    }
    val standaloneContainers = remember(state.ociContainers, allPodIds) {
        val podSet = allPodIds.toSet()
        state.ociContainers.filter { it.podId.isNullOrBlank() || it.podId !in podSet }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("oci_segment_row"),
        ) {
            val labels = listOf(
                stringResource(R.string.oci_seg_containers),
                stringResource(R.string.oci_seg_images),
                stringResource(R.string.oci_seg_volumes),
            )
            labels.forEachIndexed { idx, label ->
                SegmentedButton(
                    modifier = Modifier.testTag("oci_seg_$idx"),
                    selected = segment == idx,
                    onClick = { segment = idx },
                    shape = SegmentedButtonDefaults.itemShape(idx, labels.size),
                ) {
                    Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onOpenCompose,
                enabled = state.daemonConnected && !state.busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
            ) {
                Text(stringResource(R.string.oci_action_compose), fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = onOpenRegistries,
                enabled = !state.busy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(stringResource(R.string.oci_action_registries), color = AegisColors.OnSurface, fontSize = 12.sp)
            }
            if (state.composeDeployInProgress) {
                OutlinedButton(
                    onClick = onCancelComposeDeploy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.oci_action_cancel_deploy), color = AegisColors.Red, fontSize = 12.sp)
                }
            }
        }

        if (showProxyFallback) {
            AegisCard(
                containerColor = AegisColors.Amber.copy(alpha = 0.12f),
                borderColor = AegisColors.Amber.copy(alpha = 0.45f),
            ) {
                Text(stringResource(R.string.oci_proxy_fallback_notice), color = AegisColors.Amber, fontSize = 12.sp)
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (segment) {
                0 -> {
                    if (allPodIds.isEmpty() && standaloneContainers.isEmpty()) {
                        item(key = "oci_empty_ct") {
                            EmptyStateCard(
                                icon = Icons.Rounded.ViewInAr,
                                title = stringResource(R.string.oci_empty_containers_title),
                                body = stringResource(R.string.oci_empty_containers_body),
                                ctaLabel = stringResource(R.string.oci_action_pull),
                                onCtaClick = { showPullDialog = true },
                                ctaEnabled = !state.busy,
                            )
                        }
                    } else {
                        items(allPodIds, key = { "pod_$it" }) { pid ->
                            OciPodGroupCard(
                                podId = pid,
                                podRecord = state.ociPods.firstOrNull { it.podId == pid },
                                livePod = state.livePods[pid],
                                members = state.ociContainers.filter { it.podId == pid },
                                liveStatuses = state.liveStatuses,
                                daemonConnected = state.daemonConnected,
                                busy = state.busy,
                                onStartPod = { onStartPod(pid) },
                                onStopPod = { onStopPod(pid) },
                                onDeletePod = { onDeletePod(pid) },
                                onStartContainer = onStartContainer,
                                onRestartContainer = onRestartContainer,
                                onStopContainer = onStopContainer,
                                onOpenContainerDetail = onOpenContainerDetail,
                                onEditContainer = onEditContainer,
                                onTrimContainer = onTrimContainer,
                                onViewLogs = onViewLogs,
                                onShell = onShell,
                                onDeleteContainer = onDeleteContainer,
                                onOpenPort = openPortInBrowser,
                            )
                        }
                        if (standaloneContainers.isNotEmpty() && allPodIds.isNotEmpty()) {
                            item(key = "hdr_standalone") {
                                SectionHeader("Standalone Containers", standaloneContainers.size)
                            }
                        }
                        items(standaloneContainers, key = { "ct_${it.id}" }) { ct ->
                            OciContainerCard(
                                ct = ct,
                                live = state.liveStatuses[ct.id],
                                daemonConnected = state.daemonConnected,
                                busy = state.busy,
                                onStart = { onStartContainer(ct) },
                                onRestart = { onRestartContainer(ct) },
                                onStop = { onStopContainer(ct.id) },
                                onShell = { onShell(ct.id) },
                                onLogs = { onViewLogs(ct.id) },
                                onDetails = { onOpenContainerDetail(ct.id) },
                                onEdit = { onEditContainer(ct) },
                                onTrim = { onTrimContainer(ct.id) },
                                onDelete = { onDeleteContainer(ct.id) },
                                onOpenPort = openPortInBrowser,
                            )
                        }
                    }
                }
                1 -> {
                    item(key = "img_actions") {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { showPullDialog = true },
                                enabled = !state.busy,
                                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                            ) {
                                Text(stringResource(R.string.oci_action_pull), fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                onClick = { safArchivePicker.launch(arrayOf("*/*")) },
                                enabled = !state.busy,
                            ) {
                                Text(stringResource(R.string.oci_action_import_archive), color = AegisColors.Cyan)
                            }
                        }
                    }
                    if (state.ociImages.isEmpty()) {
                        item(key = "oci_empty_img") {
                            EmptyStateCard(
                                icon = Icons.Rounded.Layers,
                                title = stringResource(R.string.oci_empty_images_title),
                                body = stringResource(R.string.oci_empty_images_body),
                                ctaLabel = stringResource(R.string.oci_action_pull),
                                onCtaClick = { showPullDialog = true },
                                ctaEnabled = !state.busy,
                            )
                        }
                    } else {
                        items(state.ociImages, key = { "img_${it.id}" }) { img ->
                            OciImageCard(
                                image = img,
                                referencingCount = state.ociContainers.count { it.imageRef == img.reference },
                                daemonConnected = state.daemonConnected,
                                busy = state.busy,
                                onRun = { onRunImage(img) },
                                onDelete = { onDeleteImage(img.id) },
                            )
                        }
                    }
                }
                else -> {
                    item(key = "vol_actions") {
                        Button(
                            onClick = { showCreateVolDialog = true },
                            enabled = state.daemonConnected && !state.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                        ) {
                            Text(stringResource(R.string.oci_action_create_volume), fontWeight = FontWeight.Bold)
                        }
                    }
                    if (state.ociVolumes.isEmpty()) {
                        item(key = "oci_empty_vol") {
                            EmptyStateCard(
                                icon = Icons.Rounded.Storage,
                                title = stringResource(R.string.oci_empty_volumes_title),
                                body = stringResource(R.string.oci_empty_volumes_body),
                                ctaLabel = stringResource(R.string.oci_action_create_volume),
                                onCtaClick = { showCreateVolDialog = true },
                                ctaEnabled = state.daemonConnected && !state.busy,
                            )
                        }
                    } else {
                        items(state.ociVolumes, key = { "vol_${it.name}" }) { vol ->
                            val refs = state.ociContainers.filter { ct -> ct.volumes.any { it.volumeName == vol.name } }
                            OciVolumeCard(
                                volume = vol,
                                referencingNames = refs.map { it.name },
                                busy = state.busy,
                                onDelete = { onDeleteVolume(vol.name) },
                            )
                        }
                    }
                }
            }
        }
    }
}
