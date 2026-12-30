package io.github.beingnoability.aegisbox.ui

import androidx.annotation.StringRes
import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.core.AppLanguageMode
import io.github.beingnoability.aegisbox.core.DesktopInstallStage
import io.github.beingnoability.aegisbox.core.DesktopProfiles
import io.github.beingnoability.aegisbox.core.ProgressEvent

/**
 * Central mapping layer translating pure-Kotlin [ProgressEvent]s, daemon transport notices,
 * and wire option keys into localized [UiText] resources and deterministic progress fractions.
 */
object UiMessageMapper {
    fun mapProgress(
        event: ProgressEvent,
        currentProgress: Float? = null,
    ): Pair<UiText, Float?> = when (event) {
        is ProgressEvent.QueryingDistroIndex ->
            UiText.Res(R.string.prog_querying_distro_index) to (currentProgress ?: 0.04f)

        is ProgressEvent.UsingCachedDistro ->
            UiText.Res(R.string.prog_using_cached_distro, event.name) to 0.78f

        is ProgressEvent.DownloadingDistro -> {
            val text = when {
                event.pct != null && event.totalMb != null -> UiText.Res(
                    R.string.prog_downloading_distro_pct,
                    event.name,
                    event.downloadedMb,
                    event.totalMb,
                )
                event.downloadedMb > 0.0 -> UiText.Res(
                    R.string.prog_downloading_distro_mb,
                    event.name,
                    event.downloadedMb,
                )
                else -> UiText.Res(R.string.prog_downloading_distro_start, event.name)
            }
            val frac = event.pct?.let { 0.05f + (it.coerceIn(0, 100) / 100f) * 0.73f } ?: (currentProgress ?: 0.05f)
            text to frac
        }

        is ProgressEvent.DistroMirrorFallback ->
            UiText.Res(R.string.prog_distro_mirror_fallback, event.fromMirror, event.toMirror) to (currentProgress ?: 0.05f)

        is ProgressEvent.VerifyingDistro ->
            UiText.Res(R.string.prog_verifying_distro, event.name) to 0.80f

        is ProgressEvent.ResolvingImage ->
            UiText.Res(R.string.prog_resolving_image, event.ref, event.arch, event.mirror) to 0.04f

        is ProgressEvent.EndpointFallback ->
            UiText.Res(R.string.prog_endpoint_fallback, event.endpoint, event.detail) to (currentProgress ?: 0.04f)

        is ProgressEvent.SelectedManifest ->
            UiText.Res(R.string.prog_selected_manifest, event.arch, event.digestShort) to 0.08f

        is ProgressEvent.DownloadingConfig -> {
            val text = if (event.pct != null) {
                UiText.Res(R.string.prog_downloading_config_pct, event.mb)
            } else {
                UiText.Res(R.string.prog_downloading_config_mb, event.mb)
            }
            text to 0.12f
        }

        is ProgressEvent.ConfigCacheHit ->
            UiText.Res(R.string.prog_config_cache_hit, event.digestShort) to 0.14f

        is ProgressEvent.DownloadingLayer -> {
            val safeTotal = event.total.coerceAtLeast(1)
            val safeIdx = event.idx.coerceIn(1, safeTotal)
            val layerFrac = event.pct?.let { it.coerceIn(0, 100) / 100f } ?: 0.05f
            val overall = (0.15f + 0.82f * ((safeIdx - 1 + layerFrac) / safeTotal)).coerceIn(0.15f, 0.99f)
            val text = if (event.pct != null) {
                UiText.Res(R.string.prog_downloading_layer_pct, safeIdx, safeTotal, event.mb)
            } else {
                UiText.Res(R.string.prog_downloading_layer_mb, safeIdx, safeTotal, event.mb)
            }
            text to overall
        }

        is ProgressEvent.LayerCacheHit -> {
            val safeTotal = event.total.coerceAtLeast(1)
            val safeIdx = event.idx.coerceIn(1, safeTotal)
            val overall = (0.15f + 0.82f * (safeIdx.toFloat() / safeTotal)).coerceIn(0.15f, 0.99f)
            UiText.Res(R.string.prog_layer_cache_hit, safeIdx, safeTotal) to overall
        }

        is ProgressEvent.VerifyingLayer -> {
            val safeTotal = event.total.coerceAtLeast(1)
            val safeIdx = event.idx.coerceIn(1, safeTotal)
            val overall = (0.35f + 0.60f * (safeIdx.toFloat() / safeTotal)).coerceIn(0.35f, 0.98f)
            UiText.Res(R.string.prog_verifying_layer, safeIdx, safeTotal) to overall
        }

        is ProgressEvent.PulledImage ->
            UiText.Res(R.string.prog_pulled_image, event.ref, event.layerCount, event.sizeMb) to 1.0f

        is ProgressEvent.ImportingArchive -> when (event.stage) {
            ProgressEvent.ArchiveStage.UNPACKING ->
                UiText.Res(R.string.prog_importing_archive_unpack) to 0.15f
            ProgressEvent.ArchiveStage.COMPLETE ->
                UiText.Res(R.string.prog_importing_archive_done, event.ref, event.layerCount) to 1.0f
        }

        ProgressEvent.ValidatingCompose ->
            UiText.Res(R.string.prog_compose_validating) to 0.05f

        is ProgressEvent.ComposePullingImage -> {
            if (event.nested != null) {
                val (nestedText, nestedPct) = mapProgress(event.nested, currentProgress)
                val scaled = nestedPct?.let { 0.08f + it * 0.35f }
                UiText.Res(R.string.prog_compose_nested, event.serviceName, nestedText) to scaled
            } else {
                UiText.Res(R.string.prog_compose_pulling, event.serviceName, event.ref) to 0.10f
            }
        }

        is ProgressEvent.CreatingVolume ->
            UiText.Res(R.string.prog_compose_creating_volume, event.name) to 0.45f

        is ProgressEvent.CreatingPod ->
            UiText.Res(R.string.prog_compose_creating_pod, event.podId.removePrefix("pod_")) to 0.50f

        is ProgressEvent.WaitingServiceHealthy ->
            UiText.Res(R.string.prog_compose_waiting_healthy, event.name, event.timeoutSecs) to (currentProgress ?: 0.72f)

        is ProgressEvent.DeployingService -> {
            val safeTotal = event.total.coerceAtLeast(1)
            val safeIdx = event.idx.coerceIn(1, safeTotal)
            val frac = (0.52f + 0.45f * ((safeIdx - if (event.starting) 0.25f else 0.7f) / safeTotal)).coerceIn(0.52f, 0.98f)
            val resId = if (event.starting) R.string.prog_compose_starting_svc else R.string.prog_compose_deploying_svc
            UiText.Res(resId, event.name, safeIdx, safeTotal) to frac
        }
    }

    fun mapDaemonStatus(connected: Boolean, rawMsg: String): UiText = when {
        connected -> UiText.Res(R.string.msg_daemon_connected)
        rawMsg.startsWith("Listening on ctrl.sock", ignoreCase = true) -> {
            val detail = rawMsg.substringAfter("daemon:", "").trimEnd(')').trim().ifBlank { rawMsg }
            UiText.Res(R.string.msg_daemon_waiting_root, detail)
        }
        else -> {
            val detail = rawMsg.substringAfter(":", rawMsg).trim()
            UiText.Res(R.string.msg_daemon_connect_failed, detail)
        }
    }

    fun gpuTrackLabel(trackId: Int): UiText = when (trackId) {
        1 -> UiText.Res(R.string.detail_gpu_turnip)
        2 -> UiText.Res(R.string.desktop_gpu_vulkan)
        else -> UiText.Res(R.string.detail_gpu_software)
    }

    fun gpuModeLabel(mode: String): UiText = when (mode) {
        "track1_adreno_turnip" -> UiText.Res(R.string.detail_gpu_turnip)
        "track2_virgl_venus" -> UiText.Res(R.string.detail_gpu_virgl)
        "track3_software" -> UiText.Res(R.string.detail_gpu_software)
        else -> UiText.Res(R.string.detail_gpu_auto)
    }

    fun sudoPolicyLabel(policy: String): UiText = when (policy) {
        "require_token" -> UiText.Res(R.string.detail_sudo_token)
        "disabled" -> UiText.Res(R.string.detail_sudo_disabled)
        else -> UiText.Res(R.string.detail_sudo_passwordless)
    }

    fun powerProfileLabel(profile: String): UiText = when (profile) {
        "performance" -> UiText.Res(R.string.detail_power_performance)
        "server" -> UiText.Res(R.string.detail_power_server)
        else -> UiText.Res(R.string.detail_power_balanced)
    }

    fun vpnModeLabel(mode: String): UiText = when (mode) {
        "on" -> UiText.Res(R.string.settings_vpn_on)
        "off" -> UiText.Res(R.string.settings_vpn_off)
        else -> UiText.Res(R.string.settings_vpn_auto)
    }

    fun desktopProfileName(profileId: String): UiText = when (DesktopProfiles.normalizeId(profileId)) {
        DesktopProfiles.ID_XFCE -> UiText.Res(R.string.de_name_xfce)
        DesktopProfiles.ID_LXQT -> UiText.Res(R.string.de_name_lxqt)
        else -> UiText.Res(R.string.de_name_openbox)
    }

    fun desktopProfileShortName(profileId: String): UiText = when (DesktopProfiles.normalizeId(profileId)) {
        DesktopProfiles.ID_XFCE -> UiText.Res(R.string.de_short_xfce)
        DesktopProfiles.ID_LXQT -> UiText.Res(R.string.de_short_lxqt)
        else -> UiText.Res(R.string.de_short_openbox)
    }

    @StringRes
    fun desktopProfileDescRes(profileId: String): Int = when (DesktopProfiles.normalizeId(profileId)) {
        DesktopProfiles.ID_XFCE -> R.string.de_desc_xfce
        DesktopProfiles.ID_LXQT -> R.string.de_desc_lxqt
        else -> R.string.de_desc_openbox
    }

    fun desktopInstallStageLabel(stage: DesktopInstallStage?, pkgCount: Int = 0): UiText {
        if (pkgCount > 0) {
            return when (stage) {
                DesktopInstallStage.DOWNLOADING -> UiText.Res(R.string.de_stage_downloading_count, pkgCount)
                DesktopInstallStage.INSTALLING -> UiText.Res(R.string.de_stage_installing_count, pkgCount)
                DesktopInstallStage.CONFIGURING -> UiText.Res(R.string.de_stage_configuring_count, pkgCount)
                DesktopInstallStage.PREPARING -> UiText.Res(R.string.de_stage_preparing)
                DesktopInstallStage.UPDATING_INDEX -> UiText.Res(R.string.de_stage_updating_index)
                null -> UiText.Res(R.string.de_stage_installing_count, pkgCount)
            }
        }
        return when (stage) {
            DesktopInstallStage.PREPARING -> UiText.Res(R.string.de_stage_preparing)
            DesktopInstallStage.UPDATING_INDEX -> UiText.Res(R.string.de_stage_updating_index)
            DesktopInstallStage.DOWNLOADING -> UiText.Res(R.string.de_stage_downloading)
            DesktopInstallStage.INSTALLING -> UiText.Res(R.string.de_stage_installing)
            DesktopInstallStage.CONFIGURING -> UiText.Res(R.string.de_stage_configuring)
            null -> UiText.Res(R.string.desktop_boot_installing)
        }
    }

    fun appLanguageLabel(mode: AppLanguageMode): UiText = when (mode) {
        AppLanguageMode.SYSTEM -> UiText.Res(R.string.settings_language_system)
        AppLanguageMode.ENGLISH -> UiText.Res(R.string.settings_language_en)
        AppLanguageMode.SIMPLIFIED_CHINESE -> UiText.Res(R.string.settings_language_zh)
    }

    /**
     * Format a non-zero desktop install exit code cleanly:
     * - Exit 139 on 16KB page-size kernels -> clear 16KB compatibility guidance.
     * - Exit 139 on 4KB kernels -> SIGSEGV hint.
     * - Blank tail -> colon-free message (never emits a dangling trailing `:` or `：`).
     */
    fun formatDesktopInstallFailure(
        exitCode: Int,
        tail: String,
        pageSizeBytes: Long = 4096L,
    ): UiText {
        if (exitCode == 139) {
            return if (pageSizeBytes >= 16384L) {
                UiText.Res(R.string.desktop_error_exit_139_16kb)
            } else {
                UiText.Res(R.string.desktop_error_exit_139_sigsegv)
            }
        }
        val clean = tail.trim().take(140)
        return if (clean.isEmpty()) {
            UiText.Res(R.string.desktop_status_x11_install_failed_no_tail, exitCode)
        } else {
            UiText.Res(R.string.desktop_status_x11_install_failed, exitCode, clean)
        }
    }

    fun formatDesktopStartFailure(
        exitCode: Int,
        output: String,
        pageSizeBytes: Long = 4096L,
    ): UiText {
        if (exitCode == 139) {
            return formatDesktopInstallFailure(exitCode, output, pageSizeBytes)
        }
        val clean = output.trim().take(140)
        return if (clean.isEmpty()) {
            UiText.Res(R.string.desktop_status_x11_output_empty, exitCode)
        } else {
            UiText.Res(R.string.desktop_status_x11_output, clean)
        }
    }

    fun formatGpuDemoInstallFailure(
        exitCode: Int,
        output: String,
        pageSizeBytes: Long = 4096L,
    ): UiText {
        if (exitCode == 139) {
            return formatDesktopInstallFailure(exitCode, output, pageSizeBytes)
        }
        val clean = output.trim().take(120)
        return if (clean.isEmpty()) {
            UiText.Res(R.string.desktop_status_gpu_demo_install_failed_no_tail, exitCode)
        } else {
            UiText.Res(R.string.desktop_status_gpu_demo_install_failed, exitCode, clean)
        }
    }

    @StringRes
    fun distroDescriptionRes(distroId: String): Int? = when (distroId) {
        "alpine_3_21" -> R.string.distro_desc_alpine
        "ubuntu_24_04" -> R.string.distro_desc_ubuntu
        "debian_13_trixie" -> R.string.distro_desc_debian13
        "debian_12_bookworm" -> R.string.distro_desc_debian12
        "arch_linux" -> R.string.distro_desc_arch
        else -> null
    }

    private val COMPOSE_FORBIDDEN_DIRECTIVE_RE = Regex("^Forbidden directive '([^']+)' in service '([^']+)'")
    private val COMPOSE_FORBIDDEN_NET_RE = Regex("^Directive 'network_mode: ([^']+)' in service '([^']+)' is forbidden")
    private val COMPOSE_FORBIDDEN_TOP_RE = Regex("^Top-level '([^']+):' is unsupported")
    private val COMPOSE_BIND_MOUNT_RE = Regex("^Host bind mount '([^']+)' in '([^']+)' is FORBIDDEN")
    private val COMPOSE_BIND_TYPE_RE = Regex("^Host bind/tmpfs volume type '([^']+)' in '([^']+)' is forbidden")
    private val COMPOSE_VOL_FORMAT_RE = Regex("^Volume '([^']+)' in '([^']+)' must be 'named_volume:/target\\[:ro\\|:rw\\]'")
    private val COMPOSE_PROTECTED_VOL_RE = Regex("^Volume target '([^']+)' in '([^']+)' is a protected system directory")
    private val COMPOSE_PRIV_PORT_RE = Regex("^Host port (-?\\d+) in '([^']+)' refused")
    private val COMPOSE_DUP_HOST_PORT_RE = Regex("^Duplicate host port (\\S+) in Compose stack \\(service '([^']+)'\\)")
    private val COMPOSE_CT_PORT_COLLISION_RE = Regex("^Container port (\\S+) collision between '([^']+)' and '([^']+)'")
    private val COMPOSE_DUP_VOL_SHARE_RE = Regex("^Named Volume '([^']+)' cannot be mounted by both '([^']+)' and '([^']+)'")
    private val COMPOSE_DUP_VOL_TARGET_RE = Regex("^Duplicate volume target '([^']+)' in '([^']+)'")
    private val COMPOSE_CYCLE_RE = Regex("^Circular depends_on cycle involving service '([^']+)'")
    private val COMPOSE_UNKNOWN_DEP_RE = Regex("^Service '([^']+)' depends_on unknown service '([^']+)'")
    private val COMPOSE_MISSING_IMG_RE = Regex("^Service '([^']+)' requires an 'image:' reference")
    private val YAML_LINE_COL_RE = Regex("line (\\d+), column (\\d+)")

    /**
     * Map `OciComposeParser` and `snakeyaml-engine` exceptions into user-friendly bilingual [UiText]
     * messages without modifying `OciComposeParser`'s existing exception contract.
     */
    fun localizeComposeError(err: Throwable): UiText {
        val raw = err.message?.trim().orEmpty()
        if (raw == "Compose YAML is empty") {
            return UiText.Res(R.string.compose_err_empty)
        }
        if (raw.startsWith("Compose YAML exceeds 256 KiB")) {
            return UiText.Res(R.string.compose_err_too_large)
        }
        if (raw == "Compose root must be a YAML mapping" ||
            raw == "Compose YAML requires a top-level 'services:' mapping" ||
            raw == "'services:' must define at least one service"
        ) {
            return UiText.Res(R.string.compose_err_missing_services)
        }
        COMPOSE_FORBIDDEN_DIRECTIVE_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_directive, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_FORBIDDEN_NET_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_network_mode, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_FORBIDDEN_TOP_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_top_level, m.groupValues[1])
        }
        COMPOSE_BIND_MOUNT_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_bind_mount, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_BIND_TYPE_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_bind_mount, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_VOL_FORMAT_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_forbidden_bind_mount, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_PROTECTED_VOL_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_protected_vol_target, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_PRIV_PORT_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_privileged_host_port, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_DUP_HOST_PORT_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_dup_host_port, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_CT_PORT_COLLISION_RE.find(raw)?.let { m ->
            return UiText.Res(
                R.string.compose_err_container_port_collision,
                m.groupValues[1],
                m.groupValues[2],
                m.groupValues[3],
            )
        }
        COMPOSE_DUP_VOL_SHARE_RE.find(raw)?.let { m ->
            return UiText.Res(
                R.string.compose_err_dup_volume_share,
                m.groupValues[1],
                m.groupValues[2],
                m.groupValues[3],
            )
        }
        COMPOSE_DUP_VOL_TARGET_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_dup_vol_target, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_CYCLE_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_cycle, m.groupValues[1])
        }
        COMPOSE_UNKNOWN_DEP_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_unknown_dep, m.groupValues[1], m.groupValues[2])
        }
        COMPOSE_MISSING_IMG_RE.find(raw)?.let { m ->
            return UiText.Res(R.string.compose_err_missing_image, m.groupValues[1])
        }
        val isYamlEngineErr = err.javaClass.name.startsWith("org.snakeyaml.engine.")
        val locMatch = YAML_LINE_COL_RE.find(raw)
        if (isYamlEngineErr || locMatch != null) {
            val summary = raw.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("in reader,") && !it.startsWith("^") }
                ?.take(120)
                .orEmpty()
            if (locMatch != null) {
                val lineNum = locMatch.groupValues[1].toIntOrNull() ?: 1
                val colNum = locMatch.groupValues[2].toIntOrNull() ?: 1
                return UiText.Res(
                    R.string.compose_err_yaml_syntax_line,
                    lineNum,
                    colNum,
                    summary.ifBlank { raw.take(120) },
                )
            }
            return UiText.Res(R.string.compose_err_yaml_syntax, summary.ifBlank { raw.take(120) })
        }
        return UiText.Res(R.string.oci_compose_validation_err, raw.ifBlank { err.javaClass.simpleName })
    }
}
