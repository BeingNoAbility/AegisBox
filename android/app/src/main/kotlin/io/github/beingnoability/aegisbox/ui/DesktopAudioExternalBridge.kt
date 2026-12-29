package io.github.beingnoability.aegisbox.ui

import android.app.Application
import android.content.Context
import android.view.Surface
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.ExternalDisplayManager
import io.github.beingnoability.aegisbox.core.GuestScripts
import io.github.beingnoability.aegisbox.core.KeystoreTokenManager
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.NativeAudioBridge
import io.github.beingnoability.aegisbox.core.TokenDeriver
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns USB-C DP external display monitoring/projection (`ExternalDisplayManager`) and
 * per-instance low-latency AAudio bridges (`NativeAudioBridge`) for [DesktopSessionController].
 */
internal class DesktopAudioExternalBridge(
    app: Application,
    private val scope: CoroutineScope,
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val tokenManager: KeystoreTokenManager,
    private val desktopStateProvider: () -> DesktopUiState,
    private val liveStatusesProvider: () -> Map<Int, LiveInstanceStatus>,
    private val updateDesktop: ((DesktopUiState) -> DesktopUiState) -> Unit,
    private val onAttachExternalSurface: (instId: Int, surface: Surface, w: Int, h: Int, displayId: Int) -> Unit,
    private val onUpdateSurfaceSize: (w: Int, h: Int, imeVisible: Boolean) -> Unit,
    private val onDetachSurface: (expectedSurface: Surface?) -> Unit,
) {
    private val externalDisplayMgr = ExternalDisplayManager(app)
    private val audioHandles = ConcurrentHashMap<Int, Pair<Long, String>>() // instId -> (nativeHandle, token)

    @Volatile
    private var activeExternalSurface: Surface? = null

    init {
        externalDisplayMgr.startWatching()
        scope.launch {
            externalDisplayMgr.monitors.collect { mons ->
                val activeExtId = desktopStateProvider().activeExternalDisplayId
                if (activeExtId != null && mons.none { it.displayId == activeExtId }) {
                    val extSurf = activeExternalSurface
                    activeExternalSurface = null
                    externalDisplayMgr.dismiss()
                    onDetachSurface(extSurf)
                    updateDesktop {
                        it.copy(
                            externalMonitors = mons,
                            activeExternalDisplayId = null,
                            touchpadMode = false,
                            desktopStatus = UiText.Res(R.string.desktop_status_ext_disconnected),
                        )
                    }
                } else {
                    updateDesktop { it.copy(externalMonitors = mons) }
                }
            }
        }
    }

    fun toggleExternalMonitor(activityContext: Context, displayId: Int) {
        val st = desktopStateProvider()
        val instId = st.desktopInstanceId
            ?: liveStatusesProvider().values.firstOrNull { !it.isOci && it.state == "Running" }?.id
            ?: return
        if (st.activeExternalDisplayId == displayId) {
            val extSurf = activeExternalSurface
            activeExternalSurface = null
            externalDisplayMgr.dismiss()
            if (extSurf != null) onDetachSurface(extSurf)
            updateDesktop { it.copy(activeExternalDisplayId = null, touchpadMode = false) }
        } else {
            val ok = externalDisplayMgr.showOnDisplay(
                activityContext = activityContext,
                displayId = displayId,
                onSurfaceReady = { surface, w, h ->
                    activeExternalSurface = surface
                    onAttachExternalSurface(instId, surface, w, h, displayId)
                },
                onSurfaceSizeChanged = { w, h -> onUpdateSurfaceSize(w, h, false) },
                onSurfaceDestroyed = {
                    val s = activeExternalSurface
                    activeExternalSurface = null
                    onDetachSurface(s)
                },
            )
            if (ok) {
                updateDesktop {
                    it.copy(
                        activeExternalDisplayId = displayId,
                        desktopFullscreen = false,
                        touchpadMode = true,
                        desktopStatus = UiText.Res(R.string.desktop_status_ext_projecting, displayId),
                    )
                }
            }
        }
    }

    fun clearExternalSurfaceRef() {
        activeExternalSurface = null
    }

    fun stopWatchingExternalDisplays() {
        runCatching { externalDisplayMgr.stopWatching() }
    }

    fun ensureAudioBridgeForInstance(instId: Int): String {
        audioHandles[instId]?.let { return it.second }
        return startAudioBridgeForInstance(instId)
    }

    fun startAudioBridgeForInstance(instId: Int): String {
        stopAudioBridgeForInstance(instId)
        val sockPath = vault.audioSocketPath(instId)
        val token = TokenDeriver.deriveAudioToken(tokenManager.getOrCreateToken(), instId)
        val handle = NativeAudioBridge.nativeStartServer(sockPath, token)
        if (handle != 0L) {
            audioHandles[instId] = handle to token
        }
        return token
    }

    fun stopAudioBridgeForInstance(instId: Int) {
        audioHandles.remove(instId)?.let { (handle, _) ->
            NativeAudioBridge.nativeStopServer(handle)
        }
    }

    fun stopAllAudioBridges() {
        audioHandles.keys.toList().forEach { runCatching { stopAudioBridgeForInstance(it) } }
    }

    fun testContainerAudio(instId: Int) {
        scope.launch(Dispatchers.IO) {
            try {
                daemon.execCommand(instId, false, listOf("/bin/sh", "-c", GuestScripts.audioSmokeTestScript()))
                Thread.sleep(250)
                val played = audioHandles[instId]?.first?.let { NativeAudioBridge.nativeBytesPlayed(it) } ?: 0L
                updateDesktop {
                    it.copy(
                        audioBytesPlayed = played,
                        desktopStatus = UiText.Res(R.string.desktop_status_audio_ok, played),
                    )
                }
            } catch (e: Exception) {
                updateDesktop { it.copy(desktopStatus = UiText.Res(R.string.desktop_status_audio_error, e.message.orEmpty())) }
            }
        }
    }
}
