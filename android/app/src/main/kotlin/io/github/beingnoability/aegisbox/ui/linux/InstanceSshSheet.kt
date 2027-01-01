package io.github.beingnoability.aegisbox.ui.linux

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.*
import io.github.beingnoability.aegisbox.ui.*
import io.github.beingnoability.aegisbox.ui.components.*
import io.github.beingnoability.aegisbox.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstanceSshSheet(
    cfg: InstanceConfig,
    liveState: InstanceSshLiveState,
    isHostRunning: Boolean,
    isHostFrozen: Boolean = false,
    daemonConnected: Boolean = true,
    maintenanceBusy: Boolean = false,
    usedPorts: Set<Int> = emptySet(),
    onProbe: () -> Unit = {},
    onGenerateKeyPair: () -> GeneratedSshKeyPair = { SshKeyTools.generateEcdsaP256KeyPair() },
    onSaveAndApply: (InstanceSshConfig) -> Unit,
    onStopSsh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)

    var draftEnabled by remember(cfg.id, cfg.ssh) { mutableStateOf(cfg.ssh.enabled) }
    var portInput by remember(cfg.id, cfg.ssh) { mutableStateOf(cfg.ssh.port.takeIf { it in SshKeyTools.MIN_PORT..SshKeyTools.MAX_PORT }?.toString().orEmpty()) }
    var draftBindLan by remember(cfg.id, cfg.ssh) { mutableStateOf(cfg.ssh.bindLan) }
    var draftKeys by remember(cfg.id, cfg.ssh) { mutableStateOf(cfg.ssh.authorizedKeys) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }
    var pendingPrivateKey by remember { mutableStateOf<GeneratedSshKeyPair?>(null) }
    var privateKeyFeedback by remember { mutableStateOf<String?>(null) }
    var hideNoKeysError by remember(cfg.id, liveState.lastError) { mutableStateOf(false) }
    var acknowledgedSavedSeq by remember(cfg.id) { mutableStateOf(liveState.savedSeq) }
    var showSavedFeedback by remember(cfg.id) { mutableStateOf(false) }

    LaunchedEffect(liveState.savedSeq) {
        if (liveState.savedSeq > acknowledgedSavedSeq) {
            acknowledgedSavedSeq = liveState.savedSeq
            showSavedFeedback = true
        }
    }

    val defaultPort = remember(cfg.id) { SshKeyTools.resolveEffectivePort(cfg.id, 0) }
    val trimmedPort = portInput.trim()
    val parsedPort = if (trimmedPort.isEmpty()) 0 else trimmedPort.toIntOrNull()
    val portRangeInvalid = trimmedPort.isNotEmpty() && (parsedPort == null || parsedPort !in SshKeyTools.MIN_PORT..SshKeyTools.MAX_PORT)
    val effectivePort = if (!portRangeInvalid && parsedPort != null) SshKeyTools.resolveEffectivePort(cfg.id, parsedPort) else defaultPort
    val portCollision = !portRangeInvalid && (draftEnabled || trimmedPort.isNotEmpty()) && effectivePort in usedPorts
    val portErrorText = when {
        portRangeInvalid -> stringResource(R.string.ssh_port_err_range)
        portCollision -> stringResource(R.string.ssh_port_err_collision, effectivePort)
        else -> null
    }

    val busyNow by rememberUpdatedState(liveState.busy)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || !busyNow })
    LaunchedEffect(cfg.id, isHostRunning, isHostFrozen, daemonConnected) { if (isHostRunning && !isHostFrozen && daemonConnected) onProbe() }

    val pemExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-pem-file")) { uri ->
        val pem = pendingPrivateKey?.privateKeyPem
        if (uri != null && !pem.isNullOrBlank()) {
            privateKeyFeedback = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(pem.toByteArray(Charsets.UTF_8)); it.flush() } ?: error("stream unavailable")
            }.fold(
                onSuccess = { resources.getString(R.string.ssh_private_key_exported) },
                onFailure = { resources.getString(R.string.ssh_private_key_export_failed, it.message.orEmpty()) },
            )
        }
    }

    pendingPrivateKey?.let { generated ->
        val safeFile = "aegisbox_${cfg.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}_ecdsa.pem"
        PrivateKeyOneTimeDialog(
            keyPair = generated,
            feedback = privateKeyFeedback,
            onCopy = { copyToClipboard(context, "AegisBox SSH Private Key", generated.privateKeyPem, sensitive = true); privateKeyFeedback = resources.getString(R.string.ssh_private_key_copied) },
            onExport = { pemExportLauncher.launch(safeFile) },
            onDismiss = { pendingPrivateKey = null; privateKeyFeedback = null },
        )
    }

    val (pillText, pillColor) = when {
        liveState.stage == SshBusyStage.INSTALLING -> stringResource(R.string.ssh_status_installing) to cs.primary
        liveState.stage == SshBusyStage.STARTING -> stringResource(R.string.ssh_status_starting) to cs.primary
        liveState.running -> stringResource(R.string.ssh_status_running) to semantic.statusRunning
        draftEnabled && draftKeys.isEmpty() -> stringResource(R.string.ssh_status_needs_key) to semantic.statusPaused
        draftEnabled && liveState.installed == false -> stringResource(R.string.ssh_status_not_installed) to cs.onSurfaceVariant
        draftEnabled -> stringResource(R.string.ssh_status_stopped) to semantic.statusPaused
        else -> stringResource(R.string.ssh_status_off) to cs.onSurfaceVariant
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busyNow) onDismiss() },
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !busyNow),
        shape = RoundedCornerShape(topStart = AegisRadius.sheet, topEnd = AegisRadius.sheet),
        containerColor = cs.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxWidth().imePadding()) {
            Column(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    SingleLineTitle(stringResource(R.string.ssh_sheet_title), fontSize = 18.sp, modifier = Modifier.weight(1f))
                    StatusPill(text = pillText, color = pillColor, modifier = Modifier.testTag("ssh_status_pill"))
                }
                Text(stringResource(R.string.ssh_sheet_subtitle, cfg.name), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)

                when {
                    maintenanceBusy -> Text(stringResource(R.string.ssh_busy_maintenance), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                    isHostFrozen -> Text(stringResource(R.string.ssh_frozen_host_hint), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                    !isHostRunning -> Text(stringResource(R.string.ssh_stopped_host_hint), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                }
                if (DistroMirrorCatalog.resolveDistroId(cfg.distroId, cfg.distro) == null) {
                    Text(stringResource(R.string.ssh_custom_rootfs_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }

                AegisCard(containerColor = cs.surfaceContainer) {
                    SshToggleRow(stringResource(R.string.ssh_enable_switch_title), stringResource(R.string.ssh_enable_switch_desc), draftEnabled, !busyNow, "ssh_enable_switch") {
                        draftEnabled = it
                        showSavedFeedback = false
                    }
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { if (it.length <= 5 && it.all(Char::isDigit)) { portInput = it; showSavedFeedback = false } },
                        modifier = Modifier.fillMaxWidth().testTag("ssh_port_input"),
                        singleLine = true,
                        enabled = !busyNow,
                        isError = portErrorText != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = btnShape,
                        label = { Text(stringResource(R.string.ssh_port_label), fontSize = 12.sp) },
                        placeholder = { Text(stringResource(R.string.ssh_port_default_hint, defaultPort), fontSize = 12.sp) },
                        colors = aegisTextFieldColors(),
                    )
                    portErrorText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = cs.error, modifier = Modifier.testTag("ssh_port_error")) }
                    SshToggleRow(stringResource(R.string.ssh_bind_lan_title), stringResource(R.string.ssh_bind_lan_desc), draftBindLan, !busyNow, "ssh_bind_lan_switch") {
                        draftBindLan = it
                        showSavedFeedback = false
                    }
                    if (draftBindLan) {
                        Text(
                            text = stringResource(R.string.ssh_bind_lan_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.statusPaused,
                            modifier = Modifier.fillMaxWidth().testTag("ssh_bind_lan_warning").clip(btnShape)
                                .background(semantic.statusPaused.copy(alpha = 0.12f))
                                .border(0.75.dp, semantic.statusPaused.copy(alpha = 0.45f), btnShape)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                SshKeysCard(
                    keys = draftKeys,
                    busy = busyNow,
                    onKeysChanged = { updated ->
                        if (updated.size > draftKeys.size) hideNoKeysError = true
                        draftKeys = updated
                        showSavedFeedback = false
                    },
                ) {
                    val kp = onGenerateKeyPair()
                    draftKeys = SshKeyTools.sanitizeAuthorizedKeys(draftKeys + kp.publicKeyLine)
                    hideNoKeysError = true
                    showSavedFeedback = false
                    privateKeyFeedback = null
                    pendingPrivateKey = kp
                }

                AegisCard(containerColor = cs.surfaceContainer) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text(stringResource(R.string.ssh_connect_section_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                        copiedNotice?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = semantic.statusRunning) }
                    }
                    val copyCmd: (String) -> Unit = { cmd -> copyToClipboard(context, "AegisBox SSH Command", cmd, false); copiedNotice = resources.getString(R.string.ssh_cmd_copied) }
                    SshCommandRow(stringResource(R.string.ssh_connect_usb_label), DistroSshProfiles.usbForwardCommand(effectivePort), "ssh_cmd_usb", copyCmd)
                    SshCommandRow(stringResource(R.string.ssh_connect_local_label), DistroSshProfiles.localCommand(effectivePort), "ssh_cmd_local", copyCmd)
                    if (draftBindLan) SshCommandRow(stringResource(R.string.ssh_connect_lan_label), DistroSshProfiles.lanCommand(effectivePort), "ssh_cmd_lan", copyCmd)
                }
                Spacer(Modifier.height(4.dp))
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val visibleLiveError = liveState.lastError?.takeIf { raw ->
                    raw.isNotBlank() && !(raw == InstanceSshController.ERR_CODE_NO_KEYS && (draftKeys.isNotEmpty() || !draftEnabled || hideNoKeysError))
                }
                visibleLiveError?.let { raw ->
                    val resolved = when (raw) {
                        DistroSshProfiles.MARKER_UNSUPPORTED_PM -> stringResource(R.string.ssh_err_unsupported_pm)
                        InstanceSshController.ERR_CODE_NO_KEYS -> stringResource(R.string.ssh_err_no_keys)
                        else -> raw
                    }
                    Text(resolved, style = MaterialTheme.typography.bodySmall, color = cs.error, modifier = Modifier.testTag("ssh_live_error"))
                }
                if (visibleLiveError == null && showSavedFeedback && !busyNow) {
                    Text(
                        text = stringResource(R.string.ssh_msg_saved, cfg.name),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.statusRunning,
                        modifier = Modifier.testTag("ssh_saved_feedback"),
                    )
                }

                val primaryLabel = stringResource(if (draftEnabled && isHostRunning && !isHostFrozen && liveState.installed == false) R.string.ssh_install_start_btn else R.string.ssh_save_apply_btn)
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                    if (liveState.running && isHostRunning && !isHostFrozen) {
                        OutlinedButton(modifier = Modifier.weight(0.85f).testTag("ssh_stop_btn"), enabled = !busyNow && !maintenanceBusy, shape = btnShape, border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)), onClick = onStopSsh) {
                            Text(stringResource(R.string.ssh_stop_now_btn), color = cs.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Button(
                        modifier = Modifier.weight(1.15f).testTag("ssh_primary_cta_btn"),
                        enabled = !busyNow && !maintenanceBusy && portErrorText == null,
                        shape = btnShape,
                        onClick = {
                            hideNoKeysError = false
                            showSavedFeedback = false
                            onSaveAndApply(InstanceSshConfig(draftEnabled, parsedPort ?: 0, draftBindLan, draftKeys))
                        },
                    ) {
                        if (busyNow) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = cs.onPrimary); Spacer(Modifier.size(8.dp)) }
                        Text(primaryLabel, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun SshToggleRow(title: String, desc: String, checked: Boolean, enabled: Boolean, testTag: String, onCheckedChange: (Boolean) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        Switch(modifier = Modifier.testTag(testTag), checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun SshKeysCard(keys: List<String>, busy: Boolean, onKeysChanged: (List<String>) -> Unit, onGenerateKeyPair: () -> Unit) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val btnShape = RoundedCornerShape(AegisRadius.control)
    var showPaste by remember { mutableStateOf(false) }
    var pasteInput by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<String?>(null) }

    AegisCard(containerColor = cs.surfaceContainer) {
        Text(stringResource(R.string.ssh_keys_section_title, keys.size, SshKeyTools.MAX_AUTHORIZED_KEYS), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
        if (keys.isEmpty()) {
            Text(stringResource(R.string.ssh_keys_empty_hint), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        } else {
            keys.forEachIndexed { idx, rawKey ->
                val parsed = remember(rawKey) { SshKeyTools.validateAndNormalizePublicKey(rawKey) as? SshKeyValidationResult.Valid }
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                        val title = if (parsed != null && parsed.comment.isNotEmpty()) "${parsed.keyType} · ${parsed.comment}" else parsed?.keyType ?: rawKey.substringBefore(' ')
                        Text(title, style = MaterialTheme.typography.labelMedium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(parsed?.fingerprintSha256 ?: rawKey.take(32), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(modifier = Modifier.testTag("ssh_remove_key_$idx"), enabled = !busy, onClick = { onKeysChanged(keys.filterIndexed { i, _ -> i != idx }) }) {
                        Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.ssh_remove_key_cd), tint = cs.onSurfaceVariant)
                    }
                }
            }
        }
        if (showPaste) {
            OutlinedTextField(
                value = pasteInput,
                onValueChange = { pasteInput = it; pasteError = null },
                modifier = Modifier.fillMaxWidth().testTag("ssh_paste_key_input"),
                singleLine = true,
                enabled = !busy,
                shape = btnShape,
                label = { Text(stringResource(R.string.ssh_paste_key_label), fontSize = 12.sp) },
                placeholder = { Text(stringResource(R.string.ssh_paste_key_placeholder), fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                colors = aegisTextFieldColors(),
            )
            pasteError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = cs.error, modifier = Modifier.testTag("ssh_paste_key_error")) }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f).testTag("ssh_paste_key_cancel_btn"), shape = btnShape, onClick = { showPaste = false; pasteInput = ""; pasteError = null }) {
                    Text(stringResource(R.string.action_cancel), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(modifier = Modifier.weight(1f).testTag("ssh_paste_key_save_btn"), shape = btnShape, onClick = {
                    val (added, err) = tryAddPastedKey(context, pasteInput, keys)
                    if (added != null) { onKeysChanged(added); pasteInput = ""; pasteError = null; showPaste = false } else pasteError = err
                }) { Text(stringResource(R.string.ssh_paste_key_save), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        } else {
            val canAdd = !busy && keys.size < SshKeyTools.MAX_AUTHORIZED_KEYS
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f).testTag("ssh_add_key_btn"), enabled = canAdd, shape = btnShape, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp), onClick = { showPaste = true; pasteError = null }) {
                    Icon(Icons.Rounded.Key, null, Modifier.size(16.dp)); Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.ssh_add_key_btn), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                FilledTonalButton(modifier = Modifier.weight(1f).testTag("ssh_generate_key_btn"), enabled = canAdd, shape = btnShape, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp), onClick = onGenerateKeyPair) {
                    Icon(Icons.Rounded.VpnKey, null, Modifier.size(16.dp)); Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.ssh_generate_key_btn), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun tryAddPastedKey(context: Context, raw: String, existing: List<String>): Pair<List<String>?, String?> {
    if (existing.size >= SshKeyTools.MAX_AUTHORIZED_KEYS) return null to context.getString(R.string.ssh_key_err_limit, SshKeyTools.MAX_AUTHORIZED_KEYS)
    val parsed = SshKeyTools.validateAndNormalizePublicKey(raw) as? SshKeyValidationResult.Valid ?: return null to context.getString(R.string.ssh_key_err_invalid)
    val existingFps = existing.mapNotNull { (SshKeyTools.validateAndNormalizePublicKey(it) as? SshKeyValidationResult.Valid)?.fingerprintSha256 }.toSet()
    return if (parsed.fingerprintSha256 in existingFps) null to context.getString(R.string.ssh_key_err_duplicate) else (existing + parsed.normalized) to null
}

@Composable
private fun SshCommandRow(label: String, command: String, testTag: String, onCopy: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(AegisRadius.control))
                .background(semantic.terminalCanvas).border(0.75.dp, semantic.terminalBorder, RoundedCornerShape(AegisRadius.control))
                .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(command, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = semantic.terminalInk, modifier = Modifier.weight(1f).testTag(testTag))
            IconButton(onClick = { onCopy(command) }) { Icon(Icons.Rounded.ContentCopy, stringResource(R.string.ssh_copy_cmd_cd), tint = semantic.terminalInk, modifier = Modifier.size(16.dp)) }
        }
    }
}

@Composable
private fun PrivateKeyOneTimeDialog(keyPair: GeneratedSshKeyPair, feedback: String?, onCopy: () -> Unit, onExport: () -> Unit, onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)
    AlertDialog(
        modifier = Modifier.testTag("ssh_private_key_dialog"),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(AegisRadius.dialog),
        containerColor = cs.surfaceContainerLow,
        title = { Text(stringResource(R.string.ssh_private_key_dialog_title), style = MaterialTheme.typography.titleMedium, color = cs.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.ssh_private_key_dialog_warning), style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused)
                Text(keyPair.fingerprintSha256, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                feedback?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = semantic.statusRunning) }
                Button(modifier = Modifier.fillMaxWidth().testTag("ssh_private_key_copy_btn"), shape = btnShape, onClick = onCopy) { Text(stringResource(R.string.ssh_private_key_copy), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("ssh_private_key_export_btn"), shape = btnShape, onClick = onExport) { Text(stringResource(R.string.ssh_private_key_export), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        },
        confirmButton = { TextButton(modifier = Modifier.testTag("ssh_private_key_close_btn"), onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

private fun copyToClipboard(context: Context, label: String, text: String, sensitive: Boolean) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    if (sensitive) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    cm.setPrimaryClip(clip)
}
