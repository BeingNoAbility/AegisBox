package com.aegisbox.app.core

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.zip.ZipInputStream

data class InstanceConfig(
    val id: Int,
    val name: String,
    val distro: String,
    val sizeGb: Int,
    val imagePath: String,
    val deltaImagePath: String,
    val hasCheckpoint: Boolean,
    val hostSocketDir: String,
    val gpuMode: String = "auto",
    val driverProfile: String = "",
)

/**
 * Manages AegisBox's single persistent vault strictly inside `/data/user/0/<pkg>/files/vault/`.
 * Every `.img` file is created & sparsely sized by the unprivileged Android App process so it
 * carries native App UID/GID and `app_data_file` MCS SELinux context (zero `installd` uninstall friction).
 */
class VaultManager(private val context: Context) {
    val vaultRoot: File = File(context.filesDir, "vault").apply { mkdirs() }
    val instancesRoot: File = File(vaultRoot, "instances").apply { mkdirs() }
    val driversRoot: File = File(vaultRoot, "drivers").apply { mkdirs() }
    val cacheRoot: File = File(vaultRoot, "cache").apply { mkdirs() }
    val runRoot: File = File(context.cacheDir, "run").apply { mkdirs() }
    private val manifestFile: File = File(vaultRoot, "instances.json")

    fun controlSocketPath(): String = File(runRoot, "ctrl.sock").absolutePath

    fun instanceSocketDir(id: Int): File = File(runRoot, "ct_$id").apply { mkdirs() }

    fun newPtySocketPath(seq: Int): String = File(runRoot, "pty_$seq.sock").absolutePath

    fun displaySocketPath(id: Int): String = File(instanceSocketDir(id), "display.sock").absolutePath

    fun audioSocketPath(id: Int): String = File(instanceSocketDir(id), "pulse.sock").absolutePath

    fun deltaImageFile(id: Int): File = File(instancesRoot, "inst_$id/delta.img")

    fun newSessionToken64(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun deviceArch(): String {
        val abis = Build.SUPPORTED_64_BIT_ABIS
        return when {
            abis.any { it == "arm64-v8a" } -> "aarch64"
            abis.any { it == "x86_64" } -> "x86_64"
            else -> "aarch64"
        }
    }

    fun listConfigs(): List<InstanceConfig> {
        if (!manifestFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(manifestFile.readText())
            (0 until arr.length()).map { idx ->
                val o = arr.getJSONObject(idx)
                val id = o.getInt("id")
                val deltaFile = deltaImageFile(id)
                InstanceConfig(
                    id = id,
                    name = o.getString("name"),
                    distro = o.optString("distro", "Alpine Linux"),
                    sizeGb = o.optInt("sizeGb", 4),
                    imagePath = File(instancesRoot, "inst_$id/rootfs.img").absolutePath,
                    deltaImagePath = deltaFile.absolutePath,
                    hasCheckpoint = deltaFile.exists() && deltaFile.length() > 0L,
                    hostSocketDir = instanceSocketDir(id).absolutePath,
                    gpuMode = o.optString("gpuMode", "auto"),
                    driverProfile = o.optString("driverProfile", ""),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveConfigs(list: List<InstanceConfig>) {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("distro", c.distro)
                    put("sizeGb", c.sizeGb)
                    put("gpuMode", c.gpuMode)
                    put("driverProfile", c.driverProfile)
                }
            )
        }
        manifestFile.writeText(arr.toString(2))
    }

    fun updateInstanceGpu(id: Int, gpuMode: String, driverProfile: String) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(gpuMode = gpuMode, driverProfile = driverProfile) else cfg
        }
        saveConfigs(updated)
    }

    fun listDriverProfiles(): List<String> =
        driversRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    fun driverProfileDir(profile: String): File? {
        if (profile.isBlank()) return null
        val d = File(driversRoot, profile)
        return if (d.isDirectory) d else null
    }

    /**
     * Import a Turnip/Vulkan external driver (.so, .json, or AdrenoTools .zip) via Android SAF
     * strictly inside private vault/drivers/<profile>/ (mounted read-only at /run/aegis/drivers/).
     */
    fun importDriverProfile(fileName: String, input: InputStream): String {
        val base = fileName.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "driver_${System.currentTimeMillis()}" }
        val targetDir = File(driversRoot, base).apply {
            deleteRecursively()
            mkdirs()
        }
        if (fileName.endsWith(".zip", ignoreCase = true)) {
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val leaf = File(entry.name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        if (leaf.endsWith(".so") || leaf.endsWith(".json")) {
                            val outFile = File(targetDir, leaf)
                            outFile.outputStream().use { zis.copyTo(it) }
                            outFile.setReadable(true, false)
                            if (leaf.endsWith(".so")) outFile.setExecutable(true, false)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } else {
            val safeLeaf = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "libvulkan_turnip.so" }
            val outFile = File(targetDir, safeLeaf)
            input.use { inp -> outFile.outputStream().use { inp.copyTo(it) } }
            outFile.setReadable(true, false)
            if (safeLeaf.endsWith(".so")) outFile.setExecutable(true, false)
        }
        targetDir.setReadable(true, false)
        targetDir.setExecutable(true, false)
        return base
    }

    fun deleteDriverProfile(profile: String) {
        File(driversRoot, profile).deleteRecursively()
        val updated = listConfigs().map { cfg ->
            if (cfg.driverProfile == profile) cfg.copy(driverProfile = "") else cfg
        }
        saveConfigs(updated)
    }

    /**
     * Create a new instance entry and sparsely pre-size `rootfs.img` from the unprivileged App process!
     */
    fun allocateSparseInstance(name: String, distro: String, sizeGb: Int): InstanceConfig {
        val existing = listConfigs()
        val nextId = (existing.maxOfOrNull { it.id } ?: 0) + 1
        val instDir = File(instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")

        // Create sparse file natively owned by App UID with app_data_file MCS label
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(sizeGb.toLong() * 1024L * 1024L * 1024L)
        }

        val cfg = InstanceConfig(
            id = nextId,
            name = name.ifBlank { "linux-$nextId" },
            distro = distro,
            sizeGb = sizeGb,
            imagePath = imgFile.absolutePath,
            deltaImagePath = deltaImageFile(nextId).absolutePath,
            hasCheckpoint = false,
            hostSocketDir = instanceSocketDir(nextId).absolutePath,
        )
        saveConfigs(existing + cfg)
        return cfg
    }

    /** Allocate App-owned sparse OverlayFS delta.img (native App UID + app_data_file MCS label). */
    fun allocateCheckpointDelta(id: Int, sizeGb: Int = 2): File {
        val instDir = File(instancesRoot, "inst_$id").apply { mkdirs() }
        val delta = File(instDir, "delta.img")
        RandomAccessFile(delta, "rw").use { raf ->
            raf.setLength(sizeGb.toLong() * 1024L * 1024L * 1024L)
        }
        return delta
    }

    fun deleteCheckpointDelta(id: Int): Boolean {
        val f = deltaImageFile(id)
        return !f.exists() || f.delete()
    }

    fun deleteInstanceFiles(id: Int) {
        val updated = listConfigs().filterNot { it.id == id }
        saveConfigs(updated)
        File(instancesRoot, "inst_$id").deleteRecursively()
        File(runRoot, "ct_$id").deleteRecursively()
    }

    fun wipeAllVaultData() {
        vaultRoot.deleteRecursively()
        runRoot.deleteRecursively()
        vaultRoot.mkdirs()
        instancesRoot.mkdirs()
        driversRoot.mkdirs()
        cacheRoot.mkdirs()
        runRoot.mkdirs()
    }

    /**
     * Download official Alpine Linux 3.21 minirootfs (~3.5 MB) for the current device ABI (aarch64/x86_64).
     */
    fun ensureAlpineMiniRootfs(onProgress: (String) -> Unit): File {
        val arch = deviceArch()
        val fileName = "alpine-minirootfs-3.21.3-$arch.tar.gz"
        val outFile = File(cacheRoot, fileName)
        if (outFile.exists() && outFile.length() > 1_000_000L) {
            onProgress("Using cached $fileName")
            return outFile
        }
        val urlStr = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/$arch/$fileName"
        onProgress("Downloading $fileName...")
        val tmpFile = File(cacheRoot, "$fileName.part")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} downloading $urlStr")
            }
            conn.inputStream.use { inp ->
                tmpFile.outputStream().use { out ->
                    inp.copyTo(out)
                }
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress("Downloaded $fileName (${outFile.length() / 1024} KB)")
            return outFile
        } finally {
            conn.disconnect()
        }
    }

    fun copySafTarballToCache(input: InputStream, nameHint: String): File {
        val safe = nameHint.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "imported_rootfs.tar.gz" }
        val dst = File(cacheRoot, safe)
        input.use { inp ->
            dst.outputStream().use { out ->
                inp.copyTo(out)
            }
        }
        return dst
    }
}
