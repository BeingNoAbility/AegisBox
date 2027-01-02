package io.github.beingnoability.aegisbox.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.aegisbox.BuildConfig
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.AppUpdateUiState
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular

@Composable
fun SettingsAboutSection(
    updateState: AppUpdateUiState,
    onCheckForUpdates: () -> Unit,
    onOpenReleasePage: (String) -> Unit,
    versionName: String = BuildConfig.VERSION_NAME,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
    val btnShape = RoundedCornerShape(AegisRadius.control)
    val isChecking = updateState is AppUpdateUiState.Checking

    Column(
        modifier = Modifier.fillMaxWidth().testTag("settings_about_section").padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_about_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("settings_about_title"),
                )
                Text(
                    text = "v$versionName",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.testTag("settings_about_version"),
                )
            }
            Text(
                text = stringResource(R.string.settings_about_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().testTag("settings_about_subtitle"),
            )
        }

        FilledTonalButton(
            onClick = onCheckForUpdates,
            enabled = !isChecking,
            shape = btnShape,
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = cs.secondaryContainer, contentColor = cs.onSecondaryContainer),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            modifier = Modifier.fillMaxWidth().testTag("settings_check_updates_btn"),
        ) {
            if (isChecking) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = cs.primary)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_update_checking), style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else {
                Text(stringResource(R.string.settings_update_check_btn), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }

        when (updateState) {
            AppUpdateUiState.Idle, AppUpdateUiState.Checking -> Unit
            is AppUpdateUiState.UpToDate -> {
                Row(
                    modifier = Modifier.fillMaxWidth().testTag("settings_update_status_up_to_date"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = semantic.statusRunning, modifier = Modifier.size(16.dp))
                    Text(stringResource(R.string.settings_update_up_to_date, updateState.currentVersion), style = MaterialTheme.typography.bodySmall, color = semantic.statusRunning)
                }
            }
            is AppUpdateUiState.UpdateAvailable -> {
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("settings_update_status_available"),
                    shape = btnShape,
                    color = cs.primaryContainer,
                    contentColor = cs.onPrimaryContainer,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.settings_update_available, updateState.latestVersion), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.onPrimaryContainer)
                        OutlinedButton(
                            onClick = { onOpenReleasePage(updateState.releaseUrl) },
                            shape = btnShape,
                            border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.45f)),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().testTag("settings_open_release_btn"),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, tint = cs.onPrimaryContainer, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_update_open_release), style = MaterialTheme.typography.labelLarge, color = cs.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            is AppUpdateUiState.Error -> {
                Text(
                    text = stringResource(R.string.settings_update_error, updateState.message),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.error,
                    modifier = Modifier.fillMaxWidth().testTag("settings_update_status_error"),
                )
            }
        }

        Text(
            text = stringResource(R.string.settings_update_privacy_note),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().testTag("settings_update_privacy_note"),
        )
    }
}
