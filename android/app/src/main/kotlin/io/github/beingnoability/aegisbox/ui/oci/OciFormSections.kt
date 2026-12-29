package io.github.beingnoability.aegisbox.ui.oci

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.OciSecretStore
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.SectionHeader
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors

internal fun nextAutoHostPort(portRows: List<PortRowDraft>): Int {
    val used = portRows.mapNotNull { it.hostPort.trim().toIntOrNull() }.filter { it in 1..65535 }.toSet()
    if (used.isEmpty()) return 18080
    val next = (used.max() + 1).coerceAtLeast(18080)
    if (next <= 65535 && next !in used) return next
    return (18080..65535).firstOrNull { it !in used } ?: 18080
}

@Composable
internal fun OciPortsSection(
    portRows: List<PortRowDraft>,
    lanRiskAcknowledged: Boolean,
    onPortRowsChanged: (List<PortRowDraft>) -> Unit,
    onLanRiskAcknowledgedChanged: (Boolean) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val hasLanPort = portRows.any { it.bindLan }
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    AegisCard {
        SectionHeader(stringResource(R.string.oci_section_ports), portRows.size) {
            FilledTonalButton(
                modifier = Modifier.testTag("oci_form_add_port_btn"),
                onClick = {
                    val nextPort = nextAutoHostPort(portRows)
                    onPortRowsChanged(portRows + PortRowDraft(nextPort.toString(), "80", "tcp", false))
                },
                shape = btnShape,
                colors = tonalColors,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text(stringResource(R.string.oci_form_add_port), fontSize = 12.sp) }
        }
        portRows.forEachIndexed { idx, pr ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainer, RoundedCornerShape(AegisRadius.control))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val hostPortErr = isInvalidHostPortDraft(pr, portRows, idx)
                val containerPortErr = isInvalidContainerPortDraft(pr)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pr.hostPort,
                        onValueChange = { raw ->
                            val clean = raw.filter(Char::isDigit).take(5)
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(hostPort = clean) })
                        },
                        modifier = Modifier.weight(1f).testTag("oci_form_host_port_$idx"),
                        singleLine = true,
                        isError = hostPortErr,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = btnShape,
                        label = { Text(stringResource(R.string.oci_form_host_port), fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = pr.containerPort,
                        onValueChange = { raw ->
                            val clean = raw.filter(Char::isDigit).take(5)
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(containerPort = clean) })
                        },
                        modifier = Modifier.weight(1f).testTag("oci_form_container_port_$idx"),
                        singleLine = true,
                        isError = containerPortErr,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = btnShape,
                        label = { Text(stringResource(R.string.oci_form_container_port), fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            val nextProto = if (pr.protocol == "tcp") "udp" else "tcp"
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(protocol = nextProto) })
                        },
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.outline),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(pr.protocol.uppercase(), color = cs.onSurface, fontSize = 11.sp) }
                    OutlinedButton(
                        modifier = Modifier.testTag("oci_form_port_lan_$idx"),
                        onClick = {
                            val nextLan = !pr.bindLan
                            if (nextLan) onLanRiskAcknowledgedChanged(false)
                            onPortRowsChanged(portRows.toMutableList().also { it[idx] = pr.copy(bindLan = nextLan) })
                        },
                        shape = btnShape,
                        border = BorderStroke(1.dp, if (pr.bindLan) semantic.statusPaused else cs.outline),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (pr.bindLan) stringResource(R.string.oci_form_bind_lan) else "127.0.0.1",
                            color = if (pr.bindLan) semantic.statusPaused else cs.onSurface,
                            fontSize = 11.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = { onPortRowsChanged(portRows.filterIndexed { i, _ -> i != idx }) },
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) { Text(stringResource(R.string.action_remove), color = cs.error, fontSize = 11.sp) }
                }
            }
        }
        if (hasLanPort) {
            Text(
                stringResource(R.string.oci_form_lan_warning),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.statusPaused,
                fontWeight = FontWeight.SemiBold,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Checkbox(
                    modifier = Modifier.testTag("oci_form_lan_checkbox"),
                    checked = lanRiskAcknowledged,
                    onCheckedChange = onLanRiskAcknowledgedChanged,
                )
                Text(stringResource(R.string.oci_form_lan_checkbox), style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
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
    val cs = MaterialTheme.colorScheme
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val tonalColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = cs.secondaryContainer,
        contentColor = cs.onSecondaryContainer,
    )

    AegisCard {
        SectionHeader(stringResource(R.string.oci_form_named_volumes), volMounts.size) {
            FilledTonalButton(
                onClick = {
                    val nextVol = volumes.firstOrNull { v -> volMounts.none { it.volumeName == v.name } } ?: volumes.first()
                    onVolMountsChanged(volMounts + OciVolumeMountConfig(nextVol.name, "/data", false))
                },
                shape = btnShape,
                colors = tonalColors,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text(stringResource(R.string.oci_form_add_volume), fontSize = 12.sp) }
        }
        volMounts.forEachIndexed { idx, vmItem ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainer, RoundedCornerShape(AegisRadius.control))
                    .padding(10.dp),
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
                        shape = btnShape,
                        label = { Text(stringResource(R.string.oci_form_mount_path), fontSize = 11.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    FilterChip(
                        selected = vmItem.readOnly,
                        onClick = { onVolMountsChanged(volMounts.toMutableList().also { it[idx] = vmItem.copy(readOnly = !vmItem.readOnly) }) },
                        label = { Text(stringResource(if (vmItem.readOnly) R.string.oci_form_mode_ro else R.string.oci_form_mode_rw), fontSize = 11.sp) },
                    )
                    OutlinedButton(
                        onClick = { onVolMountsChanged(volMounts.filterIndexed { i, _ -> i != idx }) },
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("×", color = cs.error) }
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
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)

    AegisCard {
        SectionHeader(stringResource(R.string.oci_section_env), envRows.size)
        envRows.forEachIndexed { idx, er ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainer, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (er.isSecret) "${er.key}=••••••••" else "${er.key}=${er.value}",
                    modifier = Modifier.weight(1f),
                    color = if (er.isSecret) semantic.statusRunning else cs.onSurface,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedButton(
                    onClick = { onEnvRowsChanged(envRows.toMutableList().also { it[idx] = er.copy(isSecret = !er.isSecret) }) },
                    shape = btnShape,
                    border = BorderStroke(1.dp, cs.outline),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text(stringResource(if (er.isSecret) R.string.oci_form_env_secret_tag else R.string.oci_form_env_plain_tag), color = cs.onSurface, fontSize = 10.sp) }
                OutlinedButton(
                    onClick = { onEnvRowsChanged(envRows.filterIndexed { i, _ -> i != idx }) },
                    shape = btnShape,
                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.4f)),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("×", color = cs.error, fontSize = 11.sp) }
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
                shape = btnShape,
                label = { Text(stringResource(R.string.oci_form_env_key), fontSize = 11.sp) },
                colors = aegisTextFieldColors(),
            )
            OutlinedTextField(
                value = newEnvVal,
                onValueChange = onNewEnvValChanged,
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = btnShape,
                visualTransformation = if (newEnvSecret) PasswordVisualTransformation() else VisualTransformation.None,
                label = { Text(stringResource(R.string.oci_form_env_val), fontSize = 11.sp) },
                colors = aegisTextFieldColors(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = newEnvSecret,
                onClick = { onNewEnvSecretChanged(!newEnvSecret) },
                label = { Text(stringResource(if (newEnvSecret) R.string.oci_form_env_secret_chip else R.string.oci_form_env_plain_chip), fontSize = 11.sp) },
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
                shape = btnShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) { Text(stringResource(R.string.oci_form_add_env), fontWeight = FontWeight.SemiBold, fontSize = 12.sp) }
        }
    }
}
