package com.aegisbox.app.ui.oci

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aegisbox.app.R
import com.aegisbox.app.core.OciComposeParser
import com.aegisbox.app.ui.components.AegisCard
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.theme.AegisColors
import com.aegisbox.app.ui.theme.aegisTextFieldColors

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
    var yamlText by remember(initialYaml) { mutableStateOf(initialYaml.ifBlank { SAMPLE_NGINX_HEALTH }) }
    val previewResult = remember(yamlText) { runCatching { OciComposeParser.parse(yamlText) } }
    val hasLanWarnings = previewResult.getOrNull()?.warnings?.isNotEmpty() == true
    var lanRiskAcknowledged by remember(yamlText) { mutableStateOf(false) }

    val yamlPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onReadYamlUri(uri) { loaded -> yamlText = loaded }
        }
    }

    Scaffold(
        containerColor = AegisColors.Bg,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { SingleLineTitle(stringResource(R.string.oci_compose_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back), tint = AegisColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AegisColors.Surface)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (deployInProgress) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelDeploy,
                    ) {
                        Text(stringResource(R.string.oci_action_cancel_deploy), color = AegisColors.Red, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("compose_deploy_btn"),
                        enabled = daemonConnected && previewResult.isSuccess && (!hasLanWarnings || lanRiskAcknowledged),
                        onClick = { if (previewResult.isSuccess) onDeploy(yamlText) },
                        colors = ButtonDefaults.buttonColors(containerColor = AegisColors.Emerald, contentColor = AegisColors.Bg),
                    ) {
                        Text(stringResource(R.string.oci_compose_deploy), fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { yamlPicker.launch(arrayOf("*/*")) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(stringResource(R.string.oci_compose_load_yaml), color = AegisColors.Cyan, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { yamlText = SAMPLE_NGINX_HEALTH },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("Nginx + Healthcheck", color = AegisColors.Emerald, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { yamlText = SAMPLE_WEB_REDIS },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("Web + Redis Pod", color = AegisColors.Emerald, fontSize = 12.sp)
                }
            }

            OutlinedTextField(
                value = yamlText,
                onValueChange = { yamlText = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 280.dp)
                    .testTag("compose_yaml_input"),
                label = { Text("compose.yaml") },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = AegisColors.OnSurface,
                ),
                colors = aegisTextFieldColors(),
            )

            AegisCard {
                previewResult.onSuccess { stack ->
                    val secretCount = stack.services.sumOf { it.secretEnv.size }
                    Text(
                        text = "Ready: '${stack.stackName}' · ${stack.services.size} service(s): " +
                            stack.services.joinToString(" → ") { it.serviceName } +
                            (if (stack.declaredVolumes.isNotEmpty()) " · Volumes: ${stack.declaredVolumes.joinToString(",")}" else "") +
                            (if (secretCount > 0) " · Encrypted secrets: $secretCount" else ""),
                        color = AegisColors.Emerald,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    stack.warnings.forEach { w ->
                        Text("⚠ $w", color = AegisColors.Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (stack.warnings.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Checkbox(
                                modifier = Modifier.testTag("compose_lan_checkbox"),
                                checked = lanRiskAcknowledged,
                                onCheckedChange = { lanRiskAcknowledged = it },
                            )
                            Text(
                                stringResource(R.string.oci_form_lan_checkbox),
                                color = AegisColors.Amber,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }.onFailure { err ->
                    Text(
                        "Validation error: ${err.message}",
                        color = AegisColors.Red,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
