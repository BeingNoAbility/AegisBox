package io.github.beingnoability.aegisbox.ui.oci

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.OciComposeParser
import io.github.beingnoability.aegisbox.ui.UiMessageMapper
import io.github.beingnoability.aegisbox.ui.asString
import io.github.beingnoability.aegisbox.ui.components.AegisCard
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.aegisTextFieldColors

private val SAMPLE_WEB_REDIS = """
    name: web-cache
    services:
      redis:
        image: redis:7-alpine
        healthcheck:
          tcp_port: 6379
          interval: 5s
          timeout: 2s
          retries: 3
      web:
        image: nginx:alpine
        ports:
          - "18080:80"
        depends_on:
          redis:
            condition: service_healthy
""".trimIndent()

private val SAMPLE_NGINX_HEALTH = """
    name: web-hc
    services:
      web:
        image: nginx:alpine
        ports:
          - "18080:80"
        healthcheck:
          tcp_port: 80
          interval: 10s
          timeout: 3s
          retries: 3
        restart: on-failure
""".trimIndent()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposeEditorScreen(
    initialYaml: String,
    daemonConnected: Boolean,
    deployInProgress: Boolean,
    onBack: () -> Unit,
    onReadYamlUri: (Uri, (String) -> Unit) -> Unit,
    onDeploy: (String) -> Unit,
    onCancelDeploy: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    var yamlText by remember(initialYaml) { mutableStateOf(initialYaml.ifBlank { SAMPLE_NGINX_HEALTH }) }
    val previewResult = remember(yamlText) { runCatching { OciComposeParser.parse(yamlText) } }
    val hasLanWarnings = previewResult.getOrNull()?.warnings?.isNotEmpty() == true
    var lanRiskAcknowledged by remember(yamlText) { mutableStateOf(false) }

    val yamlPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onReadYamlUri(uri) { loaded -> yamlText = loaded }
    }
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
                title = { SingleLineTitle(stringResource(R.string.oci_compose_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = cs.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = cs.background),
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surfaceContainerLow)
                    .navigationBarsPadding()
                    .padding(horizontal = AegisSpacing.lg, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (deployInProgress) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelDeploy,
                        shape = btnShape,
                        border = BorderStroke(1.dp, cs.error.copy(alpha = 0.45f)),
                    ) { Text(stringResource(R.string.oci_action_cancel_deploy), color = cs.error, fontWeight = FontWeight.SemiBold) }
                } else {
                    Button(
                        modifier = Modifier.fillMaxWidth().testTag("compose_deploy_btn"),
                        enabled = daemonConnected && previewResult.isSuccess && (!hasLanWarnings || lanRiskAcknowledged),
                        shape = btnShape,
                        onClick = { if (previewResult.isSuccess) onDeploy(yamlText) },
                    ) { Text(stringResource(R.string.oci_compose_deploy), fontWeight = FontWeight.SemiBold) }
                }
            }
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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { yamlPicker.launch(arrayOf("*/*")) },
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(stringResource(R.string.oci_compose_load_yaml), fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { yamlText = SAMPLE_NGINX_HEALTH },
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(stringResource(R.string.oci_compose_sample_nginx), fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { yamlText = SAMPLE_WEB_REDIS },
                    shape = btnShape,
                    colors = tonalColors,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(stringResource(R.string.oci_compose_sample_web_redis), fontSize = 12.sp) }
            }

            OutlinedTextField(
                value = yamlText,
                onValueChange = { yamlText = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 260.dp)
                    .testTag("compose_yaml_input"),
                shape = btnShape,
                label = { Text("compose.yaml") },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = cs.onSurface,
                ),
                colors = aegisTextFieldColors(),
            )

            AegisCard {
                previewResult.onSuccess { stack ->
                    val secretCount = stack.services.sumOf { it.secretEnv.size }
                    val serviceCountLabel = stringResource(
                        if (stack.services.size == 1) R.string.oci_service_count_one else R.string.oci_service_count_other,
                        stack.services.size,
                    )
                    val servicesList = stack.services.joinToString(" → ") { it.serviceName }
                    val summaryParts = buildList {
                        add(stringResource(R.string.oci_compose_ready_prefix, stack.stackName))
                        add("$serviceCountLabel: $servicesList")
                        if (stack.declaredVolumes.isNotEmpty()) {
                            add(stringResource(R.string.oci_compose_ready_volumes, stack.declaredVolumes.joinToString(", ")))
                        }
                        if (secretCount > 0) {
                            add(stringResource(R.string.oci_compose_ready_secrets, secretCount))
                        }
                    }
                    Text(
                        text = summaryParts.joinToString(" · "),
                        modifier = Modifier.testTag("compose_preview_summary"),
                        color = semantic.statusRunning,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    stack.services.forEach { svc ->
                        val metaParts = buildList {
                            add(svc.image)
                            if (svc.ports.isNotEmpty()) {
                                add(svc.ports.joinToString(", ") { p ->
                                    val prefix = if (p.bindLan) "0.0.0.0:" else ""
                                    val proto = if (p.protocol.equals("tcp", ignoreCase = true)) "" else "/${p.protocol}"
                                    "$prefix${p.hostPort}:${p.containerPort}$proto"
                                })
                            }
                            svc.healthcheck?.let { hc ->
                                val hcLabel = stringResource(R.string.oci_compose_preview_healthcheck)
                                add(if (hc.tcpPort != null) "$hcLabel :${hc.tcpPort}" else hcLabel)
                            }
                            if (svc.secretEnv.isNotEmpty()) {
                                add(stringResource(R.string.oci_compose_preview_secrets, svc.secretEnv.keys.sorted().joinToString(", ")))
                            }
                        }
                        Text(
                            text = "• ${svc.serviceName} · ${metaParts.joinToString(" · ")}",
                            modifier = Modifier.testTag("compose_preview_svc_${svc.serviceName}"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    stack.warnings.forEach { w ->
                        Text(w, style = MaterialTheme.typography.bodySmall, color = semantic.statusPaused, fontWeight = FontWeight.SemiBold)
                    }
                    if (stack.warnings.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Checkbox(
                                modifier = Modifier.testTag("compose_lan_checkbox"),
                                checked = lanRiskAcknowledged,
                                onCheckedChange = { lanRiskAcknowledged = it },
                            )
                            Text(stringResource(R.string.oci_form_lan_checkbox), style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                        }
                    }
                }.onFailure { err ->
                    Text(
                        text = UiMessageMapper.localizeComposeError(err).asString(),
                        modifier = Modifier.testTag("compose_validation_error"),
                        color = cs.error,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
