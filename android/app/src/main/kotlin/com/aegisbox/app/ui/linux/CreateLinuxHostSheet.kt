package com.aegisbox.app.ui.linux

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.VaultManager
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateLinuxHostSheet(
    daemonConnected: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onDeployDistro: (distroId: String, name: String, sizeGb: Int) -> Unit,
    onPickBackup: () -> Unit,
    onPickTarball: (name: String, sizeGb: Int) -> Unit,
) {
    var mode by remember { mutableIntStateOf(0) } // 0=Distro, 1=Backup, 2=Tarball
    var selectedDistroId by remember { mutableStateOf("ubuntu_24_04") }
    val selectedSpec = VaultManager.DISTRO_CATALOG.first { it.id == selectedDistroId }
    var customName by remember(selectedDistroId) { mutableStateOf(selectedSpec.defaultInstanceName) }
    var tarName by remember { mutableStateOf("custom-linux") }
    var sizeGb by remember { mutableIntStateOf(8) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = AegisColors.Surface,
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
                        onClick = { mode = idx },
                        shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                    ) {
                        Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            when (mode) {
                0 -> {
                    Text(stringResource(R.string.linux_deploy_hint), color = AegisColors.Muted, fontSize = 12.sp)
                    VaultManager.DISTRO_CATALOG.forEach { spec ->
                        val active = spec.id == selectedDistroId
                        AegisCard(
                            containerColor = if (active) AegisColors.Emerald.copy(alpha = 0.14f) else AegisColors.SurfaceVariant,
                            borderColor = if (active) AegisColors.Emerald else AegisColors.Border,
                            onClick = { selectedDistroId = spec.id },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    spec.displayName,
                                    color = if (active) AegisColors.Emerald else AegisColors.OnSurface,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                )
                                Text(
                                    "~${spec.approxSizeMb} MB",
                                    color = AegisColors.Cyan,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                )
                            }
                            Text(spec.description, color = AegisColors.Muted, fontSize = 12.sp)
                        }
                    }
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.linux_instance_name)) },
                        colors = aegisTextFieldColors(),
                    )
                    DiskSizeRow(sizeGb = sizeGb, onSelect = { sizeGb = it })
                    Button(
                        onClick = { onDeployDistro(selectedDistroId, customName, sizeGb) },
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) { Text(stringResource(R.string.linux_deploy_btn), fontWeight = FontWeight.Bold) }
                }
                1 -> {
                    Text(stringResource(R.string.linux_restore_hint), color = AegisColors.Muted, fontSize = 13.sp)
                    Button(
                        onClick = onPickBackup,
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                    ) { Text(stringResource(R.string.linux_restore_btn), fontWeight = FontWeight.Bold) }
                }
                else -> {
                    Text(stringResource(R.string.linux_tarball_hint), color = AegisColors.Muted, fontSize = 13.sp)
                    OutlinedTextField(
                        value = tarName,
                        onValueChange = { tarName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.linux_instance_name)) },
                        colors = aegisTextFieldColors(),
                    )
                    DiskSizeRow(sizeGb = sizeGb, onSelect = { sizeGb = it })
                    Button(
                        onClick = { onPickTarball(tarName, sizeGb) },
                        enabled = daemonConnected && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
                    ) { Text(stringResource(R.string.linux_tarball_btn), fontWeight = FontWeight.Bold) }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun DiskSizeRow(sizeGb: Int, onSelect: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.linux_disk_size), color = AegisColors.Muted, fontSize = 12.sp)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(4, 8, 16, 32).forEach { gb ->
                FilterChip(selected = sizeGb == gb, onClick = { onSelect(gb) }, label = { Text("$gb GB") })
            }
        }
    }
}
