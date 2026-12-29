package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Manages OCI image cache records + content-addressed blob GC, Named Volumes, OCI Pods,
 * OCI container configs, HTTPS registry mirrors, and atomic rootfs recreate staging inside `vault/`.
 */
class OciVault(private val paths: VaultPaths) {
    companion object {
        private val SAFE_VOLUME_NAME_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")
        private val ALLOWED_POWER_PROFILES = setOf("server", "balanced", "performance")
        private val ALLOWED_RESTART_POLICIES = setOf("no", "on_failure", "unless_stopped")
    }

    /* ==================== OCI Images & Content-Addressed Blob GC ==================== */

    fun listOciImages(): List<OciImageRecord> {
        if (!paths.ociImagesFile.exists()) return emptyList()
        return runCatching {
            AegisJson.decodeFromString<List<OciImageRecord>>(
                paths.ociImagesFile.readText(Charsets.UTF_8)
            )
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciImages(list: List<OciImageRecord>) {
        paths.atomicWriteText(paths.ociImagesFile, AegisJson.encodeToString(list))
    }

    @Synchronized
    fun saveOrReplaceOciImage(record: OciImageRecord) {
        val filtered = listOciImages().filterNot { it.reference == record.reference }
        saveOciImages(filtered + record)
    }

    @Synchronized
    fun deleteOciImage(id: String) {
        val remaining = listOciImages().filterNot { it.id == id }
        saveOciImages(remaining)
        // Garbage-collect unreferenced blobs from oci_cache/blobs/sha256
        val keepHexes = remaining.flatMap { img ->
            (img.layerDigests + img.configDigest)
                .filter { it.isNotBlank() }
                .map { it.removePrefix("sha256:").lowercase() }
        }.toSet()
        paths.ociBlobsDir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.endsWith(".part") && f.name !in keepHexes) {
                runCatching { f.delete() }
            }
        }
    }

    /* ==================== Named Volumes ==================== */

    fun listOciVolumes(): List<OciVolumeConfig> {
        if (!paths.ociVolumesFile.exists()) return emptyList()
        return runCatching {
            AegisJson.decodeFromString<List<OciVolumeConfig>>(
                paths.ociVolumesFile.readText(Charsets.UTF_8)
            ).mapNotNull { vol ->
                val f = paths.volumeImageFile(vol.name)
                if (!f.exists()) null else vol.copy(imagePath = f.absolutePath)
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciVolumes(list: List<OciVolumeConfig>) {
        paths.atomicWriteText(paths.ociVolumesFile, AegisJson.encodeToString(list))
    }

    @Synchronized
    fun allocateNamedVolume(rawName: String, sizeGb: Int = 1): OciVolumeConfig {
        val name = rawName.trim()
        if (!SAFE_VOLUME_NAME_RE.matches(name)) {
            throw IllegalArgumentException("Volume name must match [a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")
        }
        val existing = listOciVolumes()
        if (existing.any { it.name == name }) {
            throw IllegalArgumentException("Volume '$name' already exists")
        }
        val safeGb = sizeGb.coerceIn(DiskStorageStats.OCI_VOLUME_MIN_GB, DiskStorageStats.OCI_VOLUME_MAX_GB)
        val imgFile = paths.volumeImageFile(name)
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
        }
        val cfg = OciVolumeConfig(name = name, sizeGb = safeGb, imagePath = imgFile.absolutePath)
        saveOciVolumes(existing + cfg)
        return cfg
    }

    @Synchronized
    fun updateNamedVolumeSizeGb(name: String, newSizeGb: Int) {
        val safeGb = newSizeGb.coerceIn(DiskStorageStats.OCI_VOLUME_MIN_GB, DiskStorageStats.OCI_VOLUME_MAX_GB)
        val updated = listOciVolumes().map { vol ->
            if (vol.name == name) vol.copy(sizeGb = safeGb) else vol
        }
        saveOciVolumes(updated)
    }

    @Synchronized
    fun deleteNamedVolume(name: String) {
        saveOciVolumes(listOciVolumes().filterNot { it.name == name })
        runCatching { paths.volumeImageFile(name).delete() }
    }

    /* ==================== OCI Containers ==================== */

    fun listOciContainers(): List<OciContainerConfig> {
        if (!paths.ociContainersFile.exists()) return emptyList()
        return runCatching {
            AegisJson.decodeFromString<List<OciContainerConfig>>(
                paths.ociContainersFile.readText(Charsets.UTF_8)
            ).map { c ->
                c.copy(
                    imagePath = paths.instanceImageFile(c.id).absolutePath,
                    hostSocketDir = paths.instanceSocketDir(c.id).absolutePath,
                    ports = c.ports.map { p ->
                        p.copy(protocol = p.protocol.lowercase().takeIf { it == "udp" } ?: "tcp")
                    },
                    podId = c.podId?.takeIf { it.isNotBlank() },
                    serviceName = c.serviceName?.takeIf { it.isNotBlank() },
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciContainers(list: List<OciContainerConfig>) {
        paths.atomicWriteText(paths.ociContainersFile, AegisJson.encodeToString(list))
    }

    @Synchronized
    fun allocateOciContainer(
        name: String,
        image: OciImageRecord,
        sizeGb: Int,
        networkMode: String,
        ports: List<OciPortConfig>,
        volumes: List<OciVolumeMountConfig>,
        overrideCmd: List<String> = emptyList(),
        overrideEntrypoint: List<String>? = null,
        customEnv: List<String>? = null,
        secretEnvKeys: List<String> = emptyList(),
        workingDir: String? = null,
        user: String? = null,
        memoryLimitMb: Int = 512,
        powerProfile: String = "server",
        restartPolicy: String = "no",
        podId: String? = null,
        serviceName: String? = null,
        healthcheck: OciHealthCheckConfig? = null,
    ): OciContainerConfig {
        val existing = listOciContainers()
        var nextId = maxOf(100, (existing.maxOfOrNull { it.id } ?: 99) + 1)
        while (File(paths.instancesRoot, "inst_$nextId").exists()) {
            nextId++
        }
        val instDir = File(paths.instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        val safeGb = sizeGb.coerceIn(DiskStorageStats.OCI_ROOTFS_MIN_GB, DiskStorageStats.OCI_ROOTFS_MAX_GB)
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
        }
        val safeName = name.trim().ifBlank {
            image.reference.substringBefore(':')
                .substringAfterLast('/')
                .replace(Regex("[^a-zA-Z0-9._-]"), "-") + "-$nextId"
        }
        val effectiveCmd = if (overrideCmd.isNotEmpty()) overrideCmd else image.cmd
        val effectiveEntrypoint = when {
            overrideEntrypoint != null -> overrideEntrypoint
            overrideCmd.isNotEmpty() -> emptyList()
            else -> image.entrypoint
        }
        val safePower = if (powerProfile in ALLOWED_POWER_PROFILES) powerProfile else "server"
        val safeRestart = if (restartPolicy in ALLOWED_RESTART_POLICIES) restartPolicy else "no"
        val cfg = OciContainerConfig(
            id = nextId,
            name = safeName,
            imageRef = image.reference,
            sizeGb = safeGb,
            imagePath = imgFile.absolutePath,
            hostSocketDir = paths.instanceSocketDir(nextId).absolutePath,
            ociUidBase = VaultPaths.computeOciUidBase(nextId),
            entrypoint = effectiveEntrypoint,
            cmd = effectiveCmd,
            env = customEnv ?: image.env,
            workingDir = workingDir ?: image.workingDir,
            user = user ?: image.user,
            networkMode = networkMode,
            ports = ports,
            volumes = volumes,
            memoryLimitMb = memoryLimitMb.coerceIn(0, 16384),
            powerProfile = safePower,
            restartPolicy = safeRestart,
            secretEnvKeys = secretEnvKeys.distinct(),
            podId = podId?.trim()?.takeIf { it.isNotEmpty() },
            serviceName = serviceName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
            healthcheck = healthcheck ?: image.healthcheck,
        )
        saveOciContainers(existing + cfg)
        return cfg
    }

    @Synchronized
    fun updateOciContainerConfig(updated: OciContainerConfig) {
        val list = listOciContainers().map { if (it.id == updated.id) updated else it }
        saveOciContainers(list)
    }

    @Synchronized
    fun setOciContainerManuallyStopped(id: Int, stopped: Boolean) {
        val list = listOciContainers().map {
            if (it.id == id) it.copy(manuallyStopped = stopped) else it
        }
        saveOciContainers(list)
    }

    @Synchronized
    fun deleteOciContainerFiles(id: Int) {
        saveOciContainers(listOciContainers().filterNot { it.id == id })
        File(paths.instancesRoot, "inst_$id").deleteRecursively()
        File(paths.runRoot, "ct_$id").deleteRecursively()
    }

    /* ==================== Opt-In OCI Pods ==================== */

    fun listOciPods(): List<OciPodRecord> {
        if (!paths.ociPodsFile.exists()) return emptyList()
        return runCatching {
            AegisJson.decodeFromString<List<OciPodRecord>>(
                paths.ociPodsFile.readText(Charsets.UTF_8)
            )
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciPods(list: List<OciPodRecord>) {
        paths.atomicWriteText(paths.ociPodsFile, AegisJson.encodeToString(list))
    }

    @Synchronized
    fun saveOrReplaceOciPod(record: OciPodRecord) {
        val list = listOciPods().filterNot { it.podId == record.podId } + record
        saveOciPods(list)
    }

    @Synchronized
    fun deleteOciPod(podId: String) {
        saveOciPods(listOciPods().filterNot { it.podId == podId })
    }

    @Synchronized
    fun removeMemberFromOciPods(memberId: Int) {
        val cur = listOciPods()
        if (cur.none { memberId in it.memberIds }) return
        val updated = cur.mapNotNull { p ->
            val rem = p.memberIds.filterNot { it == memberId }
            if (rem.isEmpty()) null else p.copy(memberIds = rem)
        }
        saveOciPods(updated)
    }

    /* ==================== Atomic OCI Rootfs Upgrade / Recreate Staging ==================== */

    /**
     * Atomically prepare a fresh sparse `rootfs.img` for upgrading/recreating an OCI container while
     * keeping Named Volumes intact AND backing up the old `rootfs.img` -> `rootfs.img.bak` so any
     * formatting/layer failure restores the original working image losslessly!
     */
    @Synchronized
    fun beginRecreateOciRootfs(id: Int, sizeGb: Int): Pair<File, File?> {
        val instDir = File(paths.instancesRoot, "inst_$id").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        val bakFile = File(instDir, "rootfs.img.bak")
        if (bakFile.exists()) bakFile.delete()
        val hasBak = if (imgFile.exists()) {
            if (!imgFile.renameTo(bakFile)) {
                throw IOException("Failed to stage backup of existing rootfs.img before recreate")
            }
            true
        } else {
            false
        }
        val safeGb = sizeGb.coerceIn(DiskStorageStats.OCI_ROOTFS_MIN_GB, DiskStorageStats.OCI_ROOTFS_MAX_GB)
        try {
            RandomAccessFile(imgFile, "rw").use { raf ->
                raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
            }
        } catch (t: Throwable) {
            runCatching { imgFile.delete() }
            if (hasBak) runCatching { bakFile.renameTo(imgFile) }
            throw t
        }
        return imgFile to (if (hasBak) bakFile else null)
    }

    @Synchronized
    fun commitRecreateOciRootfs(bakFile: File?) {
        runCatching { bakFile?.delete() }
    }

    @Synchronized
    fun rollbackRecreateOciRootfs(id: Int, bakFile: File?) {
        val instDir = File(paths.instancesRoot, "inst_$id")
        val imgFile = File(instDir, "rootfs.img")
        runCatching { imgFile.delete() }
        if (bakFile != null && bakFile.exists()) {
            runCatching { bakFile.renameTo(imgFile) }
        }
    }

    /* ==================== Ordered HTTPS Docker Hub Mirrors ==================== */

    fun listOciMirrors(): List<String> {
        if (!paths.ociMirrorsFile.exists()) return emptyList()
        return runCatching {
            AegisJson.decodeFromString<List<String>>(
                paths.ociMirrorsFile.readText(Charsets.UTF_8)
            ).map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveOciMirrors(rawMirrors: List<String>) {
        val cleaned = rawMirrors.mapNotNull { raw ->
            val h = raw.trim()
                .lowercase()
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
            if (h.isEmpty() || h.contains('/') || h.contains('?') ||
                h.contains('#') || h.contains('@') || h.any { it <= ' ' }
            ) {
                null
            } else {
                h
            }
        }.distinct().take(8)
        paths.atomicWriteText(paths.ociMirrorsFile, AegisJson.encodeToString(cleaned))
    }
}
