package com.aegisbox.app.ui.oci

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.OciSecretStore
import com.aegisbox.app.core.OciVolumeConfig
import com.aegisbox.app.core.OciVolumeMountConfig
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.SectionHeader
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

@Composable
internal fun OciPortsSection(
    portRows: List<PortRowDraft>,
    lanRiskAcknowledged: Boolean,
    onPortRowsChanged: (List<PortRowDraft>) -> Unit,
    onLanRiskAcknowledgedChanged: (Boolean) -> Unit,
) {
    val hasLanPort = portRows.any { it.bindLan }
    AegisCard {
        SectionHeader("Published Ports", portRows.size) {
            OutlinedButton(
                onClick = { onPortRowsChanged(portRows + PortRowDraft("18080", "80", "tcp", false)) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("+ Port", color = AegisColors.Cyan, fontSize = 12.sp) }
        }
        portRows.forEachIndexed { idx, pr ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AegisColors.TerminalBg, RoundedCornerShape(10.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pr.hostPort,
                        onValueChange = { v -> onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(hostPort = v) }) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Host Port", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = pr.containerPort,
                        onValueChange = { v -> onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(containerPort = v) }) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Container Port", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            val nextProto = if (pr.protocol == "tcp") "udp" else "tcp"
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(protocol = nextProto) })
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(pr.protocol.uppercase(), color = AegisColors.Cyan, fontSize = 11.sp) }
                    OutlinedButton(
                        modifier = Modifier.testTag("oci_form_port_lan_$idx"),
                        onClick = {
                            val nextLan = !pr.bindLan
                            if (nextLan) onLanRiskAcknowledgedChanged(false)
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(bindLan = nextLan) })
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (pr.bindLan) "LAN 0.0.0.0 ⚠" else "127.0.0.1",
                            color = if (pr.bindLan) AegisColors.Amber else AegisColors.Emerald,
                            fontSize = 11.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = { onPortRowsChanged(portRows.filterIndexed { i, _ -> i != idx }) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(stringResource(R.string.action_remove), color = AegisColors.Red, fontSize = 11.sp) }
                }
            }
        }
        if (hasLanPort) {
            Text(
                stringResource(R.string.oci_form_lan_warning),
                color = AegisColors.Amber,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Checkbox(
                    modifier = Modifier.testTag("oci_form_lan_checkbox"),
                    checked = lanRiskAcknowledged,
                    onCheckedChange = onLanRiskAcknowledgedChanged,
                )
                Text(stringResource(R.string.oci_form_lan_checkbox), color = AegisColors.Amber, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun OciVolumesSection(
    volumes: List<OciVolumeConfig>,
    volMounts: List<OciVolumeMountConfig>,
    onVolMountsChanged: (List<OciVolumeMountConfig>) -> Unit,
) {
    AegisCard {
        SectionHeader("Named Volumes", volMounts.size) {
            OutlinedButton(
                onClick = {
                    val nextVol = volumes.firstOrNull { v -> volMounts.none { it.volumeName == v.name } } ?: volumes.first()
                    onVolMountsChanged(volMounts + OciVolumeMountConfig(nextVol.name, "/data", false))
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("+ Volume", color = AegisColors.Amber, fontSize = 12.sp) }
        }
        volMounts.forEachIndexed { idx, vmItem ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AegisColors.TerminalBg, RoundedCornerShape(10.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    volumes.forEach { v ->
                        FilterChip(
                            selected = vmItem.volumeName == v.name,
                            onClick = { onVolMountsChanged(volMounts.toMutableList().also { it[idx] = vmItem.copy(volumeName = v.name) }) },
                            label = { Text(v.name, fontSize = 11.sp) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = vmItem.targetPath,
                        onValueChange = { t -> onVolMountsChanged(volMounts.toMutableList().also { it[idx] = vmItem.copy(targetPath = t) }) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Mount Path", fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    FilterChip(
                        selected = vmItem.readOnly,
                        onClick = { onVolMountsChanged(volMounts.toMutableList().also { it[idx] = vmItem.copy(readOnly = !vmItem.readOnly) }) },
                        label = { Text(if (vmItem.readOnly) "RO" else "RW", fontSize = 11.sp) },
                    )
                    OutlinedButton(
                        onClick = { onVolMountsChanged(volMounts.filterIndexed { i, _ -> i != idx }) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("×", color = AegisColors.Red) }
                }
            }
        }
    }
}

@Composable
internal fun OciEnvSecretsSection(
    envRows: List<EnvRowDraft>,
    newEnvKey: String,
    newEnvVal: String,
    newEnvSecret: Boolean,
    onEnvRowsChanged: (List<EnvRowDraft>) -> Unit,
    onNewEnvKeyChanged: (String) -> Unit,
    onNewEnvValChanged: (String) -> Unit,
    onNewEnvSecretChanged: (Boolean) -> Unit,
) {
    AegisCard {
        SectionHeader("Environment & Encrypted Secrets", envRows.size)
        envRows.forEachIndexed { idx, er ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AegisColors.TerminalBg, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (er.isSecret) "${er.key}=••••••••" else "${er.key}=${er.value.take(28)}",
                    modifier = Modifier.weight(1f),
                    color = if (er.isSecret) AegisColors.Emerald else AegisColors.OnSurface,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
                OutlinedButton(
                    onClick = { onEnvRowsChanged(envRows.toMutableList().also { it[idx] = er.copy(isSecret = !er.isSecret) }) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text(if (er.isSecret) "Secret" else "Plain", fontSize = 10.sp) }
                OutlinedButton(
                    onClick = { onEnvRowsChanged(envRows.filterIndexed { i, _ -> i != idx }) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("×", color = AegisColors.Red, fontSize = 11.sp) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = newEnvKey,
                onValueChange = { k ->
                    onNewEnvKeyChanged(k)
                    if (OciSecretStore.isLikelySecretEnvKey(k)) onNewEnvSecretChanged(true)
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("Key", fontSize = 11.sp) },
                colors = aegisTextFieldColors(),
            )
            OutlinedTextField(
                value = newEnvVal,
                onValueChange = onNewEnvValChanged,
                modifier = Modifier.weight(1f),
                singleLine = true,
                visualTransformation = if (newEnvSecret) PasswordVisualTransformation() else VisualTransformation.None,
                label = { Text("Value", fontSize = 11.sp) },
                colors = aegisTextFieldColors(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = newEnvSecret,
                onClick = { onNewEnvSecretChanged(!newEnvSecret) },
                label = { Text(if (newEnvSecret) "Encrypted Secret" else "Plain Variable", fontSize = 11.sp) },
            )
            Button(
                onClick = {
                    val k = newEnvKey.trim()
                    if (k.isNotEmpty()) {
                        onEnvRowsChanged(envRows.filterNot { it.key == k } + EnvRowDraft(k, newEnvVal, newEnvSecret))
                        onNewEnvKeyChanged("")
                        onNewEnvValChanged("")
                        onNewEnvSecretChanged(false)
                    }
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Cyan, contentColor = AegisColors.Bg),
            ) { Text("+ Add", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
        }
    }
}
