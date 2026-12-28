package com.aegisbox.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.aegisbox.app.R
import com.aegisbox.app.ui.components.SingleLineTitle
import com.aegisbox.app.ui.components.StatusPill
import com.aegisbox.app.ui.theme.AegisColors

@Composable
internal fun ImmersiveSystemBarsEffect(immersive: Boolean) {
    val context = LocalContext.current
    DisposableEffect(immersive) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (controller != null) {
            if (immersive) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (immersive) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return cur as? Activity
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AegisMainScaffold(
    selectedTab: Int,
    daemonConnected: Boolean,
    busy: Boolean,
    snackbarHostState: SnackbarHostState? = null,
    onSelectTab: (Int) -> Unit,
    onConnect: () -> Unit,
    onOpenHostOverview: () -> Unit,
    busyProgress: Float? = null,
    busyLabel: String = "",
    canCancelBusy: Boolean = false,
    onCancelBusy: () -> Unit = {},
    hideChrome: Boolean = false,
    content: @Composable () -> Unit,
) {
    val configWide = LocalConfiguration.current.screenWidthDp >= 600
    val navItems = listOf(
        Triple(0, Icons.Rounded.Computer, stringResource(R.string.nav_linux)),
        Triple(1, Icons.Rounded.ViewInAr, stringResource(R.string.nav_containers)),
        Triple(2, Icons.Rounded.Terminal, stringResource(R.string.nav_workspace)),
        Triple(3, Icons.Rounded.Settings, stringResource(R.string.nav_settings)),
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWideScreen = maxWidth >= 600.dp || (configWide && maxWidth >= 560.dp)
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = if (hideChrome) AegisColors.TerminalBg else AegisColors.Bg,
            contentWindowInsets = if (hideChrome) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
            snackbarHost = {
                if (snackbarHostState != null) {
                    SnackbarHost(hostState = snackbarHostState)
                }
            },
            topBar = {
                if (!hideChrome) {
                    TopAppBar(
                        title = { SingleLineTitle(text = stringResource(R.string.app_name), fontSize = 20.sp) },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = AegisColors.Surface),
                        actions = {
                            StatusPill(
                                modifier = Modifier.testTag("daemon_status_pill"),
                                text = if (daemonConnected) stringResource(R.string.status_online)
                                else stringResource(R.string.status_offline),
                                color = if (daemonConnected) AegisColors.Emerald else AegisColors.Amber,
                                onClick = { if (daemonConnected) onOpenHostOverview() else onConnect() },
                            )
                            Spacer(Modifier.width(12.dp))
                        },
                    )
                }
            },
            bottomBar = {
                if (!hideChrome && !isWideScreen) {
                    NavigationBar(
                        modifier = Modifier.testTag("aegis_bottom_nav"),
                        containerColor = AegisColors.Surface,
                    ) {
                        navItems.forEach { (idx, icon, label) ->
                            NavigationBarItem(
                                modifier = Modifier.testTag("nav_tab_$idx"),
                                selected = selectedTab == idx,
                                onClick = { onSelectTab(idx) },
                                icon = { Icon(imageVector = icon, contentDescription = label) },
                                label = {
                                    Text(
                                        text = label,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(if (hideChrome) PaddingValues(0.dp) else innerPadding),
            ) {
                if (!hideChrome && isWideScreen) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight().testTag("aegis_nav_rail"),
                        containerColor = AegisColors.Surface,
                    ) {
                        navItems.forEach { (idx, icon, label) ->
                            NavigationRailItem(
                                modifier = Modifier.testTag("nav_tab_$idx"),
                                selected = selectedTab == idx,
                                onClick = { onSelectTab(idx) },
                                icon = { Icon(imageVector = icon, contentDescription = label) },
                                label = {
                                    Text(
                                        text = label,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    if (!hideChrome && busy) {
                        BusyProgressStrip(
                            progress = busyProgress,
                            label = busyLabel,
                            canCancel = canCancelBusy,
                            onCancel = onCancelBusy,
                        )
                    }
                    if (!hideChrome && !daemonConnected) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(AegisColors.Amber.copy(alpha = 0.14f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.daemon_offline_banner),
                                modifier = Modifier.weight(1f),
                                color = AegisColors.Amber,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Button(
                                onClick = onConnect,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AegisColors.Emerald,
                                    contentColor = AegisColors.Bg,
                                ),
                            ) {
                                Text(stringResource(R.string.action_connect), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        content()
                    }
                }
            }
        }
    }
}

@Composable
private fun BusyProgressStrip(
    progress: Float?,
    label: String,
    canCancel: Boolean,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AegisColors.SurfaceVariant)
            .testTag("busy_progress_strip"),
    ) {
        if (progress != null) {
            val clamped = progress.coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { clamped },
                modifier = Modifier.fillMaxWidth(),
                color = AegisColors.Emerald,
                trackColor = AegisColors.Surface,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = AegisColors.Emerald,
                trackColor = AegisColors.Surface,
            )
        }
        if (label.isNotBlank() || progress != null || canCancel) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label.ifBlank { "Working..." },
                    modifier = Modifier.weight(1f),
                    color = AegisColors.OnSurface,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (progress != null) {
                    Text(
                        text = "${(progress.coerceIn(0f, 1f) * 100).toInt()}%",
                        color = AegisColors.Emerald,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (canCancel) {
                    TextButton(
                        modifier = Modifier.testTag("busy_cancel_btn"),
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            color = AegisColors.Amber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}
