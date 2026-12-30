package io.github.beingnoability.aegisbox.core

/**
 * Pure-Kotlin structured progress events emitted by core downloader, OCI registry,
 * archive importer, and Compose deployment pipelines (zero `android.*` dependencies).
 */
sealed interface ProgressEvent {
    // Official Linux distribution downloads
    data class QueryingDistroIndex(val productKey: String, val mirrorLabel: String = "") : ProgressEvent
    data class UsingCachedDistro(val name: String) : ProgressEvent
    data class DownloadingDistro(
        val name: String,
        val pct: Int?,
        val downloadedMb: Double,
        val totalMb: Double?,
        val mirrorLabel: String = "",
    ) : ProgressEvent
    data class DistroMirrorFallback(
        val fromMirror: String,
        val toMirror: String,
        val detail: String = "",
    ) : ProgressEvent
    data class VerifyingDistro(val name: String, val sizeMb: Long = 0L) : ProgressEvent

    // OCI registry image pull
    data class ResolvingImage(
        val ref: String,
        val arch: String,
        val mirror: String,
    ) : ProgressEvent
    data class EndpointFallback(val endpoint: String, val detail: String) : ProgressEvent
    data class SelectedManifest(val arch: String, val digestShort: String) : ProgressEvent
    data class DownloadingConfig(val pct: Int?, val mb: Double) : ProgressEvent
    data class ConfigCacheHit(val digestShort: String) : ProgressEvent
    data class DownloadingLayer(
        val idx: Int,
        val total: Int,
        val pct: Int?,
        val mb: Double,
    ) : ProgressEvent
    data class LayerCacheHit(val idx: Int, val total: Int) : ProgressEvent
    data class VerifyingLayer(val idx: Int, val total: Int) : ProgressEvent
    data class PulledImage(val ref: String, val layerCount: Int, val sizeMb: Long) : ProgressEvent

    // Offline OCI archive SAF import
    enum class ArchiveStage { UNPACKING, COMPLETE }
    data class ImportingArchive(
        val stage: ArchiveStage,
        val ref: String = "",
        val layerCount: Int = 0,
    ) : ProgressEvent

    // Multi-service Compose deployment
    data object ValidatingCompose : ProgressEvent
    data class ComposePullingImage(
        val serviceName: String,
        val ref: String,
        val nested: ProgressEvent? = null,
    ) : ProgressEvent
    data class CreatingVolume(val name: String) : ProgressEvent
    data class CreatingPod(val podId: String) : ProgressEvent
    data class WaitingServiceHealthy(val name: String, val timeoutSecs: Int) : ProgressEvent
    data class DeployingService(
        val name: String,
        val idx: Int,
        val total: Int,
        val starting: Boolean = false,
    ) : ProgressEvent
}
