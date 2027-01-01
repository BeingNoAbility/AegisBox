package io.github.beingnoability.aegisbox.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.components.SingleLineTitle
import io.github.beingnoability.aegisbox.ui.components.StatusDot
import io.github.beingnoability.aegisbox.ui.components.StatusPill
import io.github.beingnoability.aegisbox.ui.theme.AegisRadius
import io.github.beingnoability.aegisbox.ui.theme.AegisSpacing
import io.github.beingnoability.aegisbox.ui.theme.AegisTheme
import io.github.beingnoability.aegisbox.ui.theme.tabular
import io.github.beingnoability.aegisbox.ui.workspace.DesktopOrientationMode

@Composable
internal fun ImmersiveSystemBarsEffect(immersive: Boolean, darkTheme: Boolean) {
    val context = LocalContext.current
    DisposableEffect(immersive, darkTheme) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (controller != null) {
            if (immersive) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.isAppearanceLightStatusBars = false
                controller.isAppearanceLightNavigationBars = false
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
        onDispose {
            if (immersive && controller != null) {
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
}

internal fun resolveDesktopRequestedOrientation(mode: DesktopOrientationMode): Int =
    when (mode) {
        DesktopOrientationMode.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        DesktopOrientationMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        DesktopOrientationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        DesktopOrientationMode.SENSOR -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
    }

internal fun resolveOrientationRestoreSteps(
    lastAppliedMode: DesktopOrientationMode,
    preDesktopOrientation: Int,
    currentOrientation: Int,
): List<Int> {
    if (lastAppliedMode == DesktopOrientationMode.AUTO) return emptyList()
    if (preDesktopOrientation != Configuration.ORIENTATION_UNDEFINED &&
        currentOrientation != preDesktopOrientation
    ) {
        val restoreAxis = if (preDesktopOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        return listOf(restoreAxis, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    }
    return listOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
}

/**
 * Applies the active Desktop orientation mode (`AUTO`, `LANDSCAPE`, `PORTRAIT`, `SENSOR`) and
 * cleanly restores the pre-Desktop axis on exit (2-step settle on OEM ROMs like RedMagic OS when
 * the axis changed, immediate 1-step release when unchanged, and zero calls for `AUTO`).
 */
@Composable
internal fun DesktopOrientationEffect(
    isDesktopActive: Boolean,
    effectiveMode: DesktopOrientationMode,
    releaseDelayMs: Long = 500L,
) {
    val context = LocalContext.current
    var wasActive by remember { mutableStateOf(false) }
    var preDesktopOrientation by remember { mutableIntStateOf(Configuration.ORIENTATION_UNDEFINED) }
    var lastAppliedMode by remember { mutableStateOf(DesktopOrientationMode.AUTO) }

    val activeModeKey = if (isDesktopActive) effectiveMode else null
    LaunchedEffect(isDesktopActive, activeModeKey) {
        val activity = context.findActivity() ?: return@LaunchedEffect
        val curOrientation = activity.resources.configuration.orientation
        if (isDesktopActive) {
            if (!wasActive) {
                if (preDesktopOrientation == Configuration.ORIENTATION_UNDEFINED) {
                    preDesktopOrientation = curOrientation
                }
                wasActive = true
            }
            val desired = resolveDesktopRequestedOrientation(effectiveMode)
            if (effectiveMode != DesktopOrientationMode.AUTO || lastAppliedMode != DesktopOrientationMode.AUTO) {
                activity.requestedOrientation = desired
            }
            lastAppliedMode = effectiveMode
        } else if (wasActive) {
            val modeToRestore = lastAppliedMode
            val pre = preDesktopOrientation
            wasActive = false
            lastAppliedMode = DesktopOrientationMode.AUTO
            val steps = resolveOrientationRestoreSteps(modeToRestore, pre, curOrientation)
            steps.forEachIndexed { idx, orientation ->
                activity.requestedOrientation = orientation
                if (idx < steps.lastIndex) {
                    delay(releaseDelayMs)
                }
            }
            preDesktopOrientation = Configuration.ORIENTATION_UNDEFINED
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
    busyLabel: UiText? = null,
    canCancelBusy: Boolean = false,
    onCancelBusy: () -> Unit = {},
    hideChrome: Boolean = false,
    content: @Composable () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val semantic = AegisTheme.semantic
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
            containerColor = if (hideChrome) semantic.terminalCanvas else cs.background,
            contentWindowInsets = if (hideChrome) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing.exclude(WindowInsets.ime),
            snackbarHost = { if (snackbarHostState != null) SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                if (!hideChrome) {
                    TopAppBar(
                        title = { SingleLineTitle(stringResource(R.string.app_name), fontSize = 20.sp, color = cs.onBackground) },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = cs.background,
                            scrolledContainerColor = cs.background,
                            titleContentColor = cs.onBackground,
                        ),
                        actions = {
                            StatusPill(
                                modifier = Modifier.testTag("daemon_status_pill"),
                                text = if (daemonConnected) stringResource(R.string.status_online) else stringResource(R.string.status_offline),
                                color = if (daemonConnected) semantic.statusRunning else semantic.statusPaused,
                                onClick = { if (daemonConnected) onOpenHostOverview() else onConnect() },
                            )
                            Spacer(Modifier.width(AegisSpacing.md))
                        },
                    )
                }
            },
            bottomBar = {
                if (!hideChrome && !isWideScreen) {
                    NavigationBar(
                        modifier = Modifier.testTag("aegis_bottom_nav"),
                        containerColor = cs.surfaceContainerLow,
                        tonalElevation = 0.dp,
                    ) {
                        val barColors = NavigationBarItemDefaults.colors(
                            selectedIconColor = cs.onSecondaryContainer,
                            selectedTextColor = cs.onSurface,
                            indicatorColor = cs.secondaryContainer,
                            unselectedIconColor = cs.onSurfaceVariant,
                            unselectedTextColor = cs.onSurfaceVariant,
                        )
                        navItems.forEach { (idx, icon, label) ->
                            NavigationBarItem(
                                modifier = Modifier.testTag("nav_tab_$idx"),
                                selected = selectedTab == idx,
                                onClick = { onSelectTab(idx) },
                                colors = barColors,
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            val appliedPadding = if (hideChrome) PaddingValues(0.dp) else innerPadding
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(appliedPadding)
                    .consumeWindowInsets(appliedPadding),
            ) {
                if (!hideChrome && isWideScreen) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight().testTag("aegis_nav_rail"),
                        containerColor = cs.surfaceContainerLow,
                    ) {
                        val railColors = NavigationRailItemDefaults.colors(
                            selectedIconColor = cs.onSecondaryContainer,
                            selectedTextColor = cs.onSurface,
                            indicatorColor = cs.secondaryContainer,
                            unselectedIconColor = cs.onSurfaceVariant,
                            unselectedTextColor = cs.onSurfaceVariant,
                        )
                        navItems.forEach { (idx, icon, label) ->
                            NavigationRailItem(
                                modifier = Modifier.testTag("nav_tab_$idx"),
                                selected = selectedTab == idx,
                                onClick = { onSelectTab(idx) },
                                colors = railColors,
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (!hideChrome && busy) {
                        BusyProgressStrip(busyProgress, busyLabel, canCancelBusy, onCancelBusy)
                    }
                    if (!hideChrome && !daemonConnected) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AegisSpacing.lg, vertical = AegisSpacing.xs)
                                .background(cs.surfaceContainer, RoundedCornerShape(16.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StatusDot(color = semantic.statusPaused, size = 7.dp)
                            Text(
                                text = stringResource(R.string.daemon_offline_banner),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Button(
                                onClick = onConnect,
                                enabled = !busy,
                                shape = RoundedCornerShape(AegisRadius.control),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(stringResource(R.string.action_connect), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            }
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) { content() }
                }
            }
        }
    }
}

@Composable
private fun BusyProgressStrip(
    progress: Float?,
    label: UiText?,
    canCancel: Boolean,
    onCancel: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val resolvedLabel = label?.asString().orEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(cs.surfaceContainer)
            .padding(top = 6.dp, bottom = 4.dp)
            .testTag("busy_progress_strip"),
    ) {
        val barMod = Modifier
            .fillMaxWidth()
            .padding(horizontal = AegisSpacing.lg)
            .height(3.dp)
            .clip(RoundedCornerShape(AegisRadius.pill))
        if (progress != null) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = barMod,
                color = cs.primary,
                trackColor = cs.surfaceContainerHigh,
                drawStopIndicator = {},
            )
        } else {
            LinearProgressIndicator(modifier = barMod, color = cs.primary, trackColor = cs.surfaceContainerHigh)
        }
        if (resolvedLabel.isNotBlank() || progress != null || canCancel) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AegisSpacing.lg, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = resolvedLabel.ifBlank { stringResource(R.string.status_working) },
                    modifier = Modifier.weight(1f).testTag("busy_progress_label"),
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (progress != null) {
                    Text(
                        text = "${(progress.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = cs.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (canCancel) {
                    TextButton(
                        modifier = Modifier.testTag("busy_cancel_btn"),
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text(stringResource(R.string.action_cancel), style = MaterialTheme.typography.labelSmall, color = cs.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
