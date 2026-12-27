package com.aegisbox.app.core

import android.content.Context
import android.os.Build
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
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
    val sudoPolicy: String = "passwordless",
)

/**
 * Manages AegisBox's single persistent vault strictly inside `/data/user/0/<pkg>/files/vault/`.
 * Every `.img` file is created & sparsely sized by the unprivileged Android App process so it
 * carries native App UID/GID and `app_data_file` MCS SELinux context (zero `installd` uninstall friction).
 */
class VaultManager(private val context: Context) {
    companion object {
        private const val MAX_DRIVER_ZIP_ENTRIES = 32
        private const val MAX_DRIVER_ZIP_BYTES = 64L * 1024L * 1024L // 64 MiB uncompressed cap

        // Official Alpine Linux 3.21.3 minirootfs SHA-256 digests (verified live from dl-cdn.alpinelinux.org)
        private val ALPINE_3_21_3_SHA256 = mapOf(
            "aarch64" to "ead8a4b37867bd19e7417dd078748e2312c0aea364403d96758d63ea8ff261ea",
            "x86_64" to "1a694899e406ce55d32334c47ac0b2efb6c06d7e878102d1840892ad44cd5239",
        )
    }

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

    /**
     * Detect the NATIVE kernel architecture (`x86_64` vs `aarch64`).
     * Uses `Os.uname().machine` first, then primary ABI (`SUPPORTED_64_BIT_ABIS.firstOrNull()`),
     * so x86_64 emulators with libhoudini/libndk_translation ARM bridges NEVER mis-download aarch64 rootfs!
     */
    fun deviceArch(): String {
        val machine = runCatching { Os.uname().machine }.getOrNull().orEmpty()
        return when {
            machine == "x86_64" || machine == "amd64" -> "x86_64"
            machine == "aarch64" || machine == "arm64" -> "aarch64"
            else -> when (Build.SUPPORTED_64_BIT_ABIS.firstOrNull()) {
                "x86_64" -> "x86_64"
                "arm64-v8a" -> "aarch64"
                else -> "aarch64"
            }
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
                    sudoPolicy = o.optString("sudoPolicy", "passwordless"),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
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
                    put("sudoPolicy", c.sudoPolicy)
                }
            )
        }
        // Atomic write: temp file -> fsync -> rename so mid-crash power loss never truncates instances.json!
        val tmp = File(vaultRoot, "instances.json.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(arr.toString(2).toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(manifestFile)) {
            tmp.copyTo(manifestFile, overwrite = true)
            tmp.delete()
        }
    }

    fun updateInstanceGpu(id: Int, gpuMode: String, driverProfile: String) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(gpuMode = gpuMode, driverProfile = driverProfile) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceSudoPolicy(id: Int, sudoPolicy: String) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(sudoPolicy = sudoPolicy) else cfg
        }
        saveConfigs(updated)
    }

    fun listDriverProfiles(): List<String> =
        driversRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /** Canonical containment check prevents path traversal via malicious profile names (`../`). */
    fun driverProfileDir(profile: String): File? {
        if (profile.isBlank() || profile.contains('/') || profile.contains('\\') || profile == "." || profile == "..") {
            return null
        }
        val rootCanon = runCatching { driversRoot.canonicalFile }.getOrNull() ?: return null
        val cand = runCatching { File(rootCanon, profile).canonicalFile }.getOrNull() ?: return null
        if (cand.parentFile != rootCanon || !cand.isDirectory) return null
        return cand
    }

    /**
     * Import a Linux glibc/musl Turnip/Vulkan external driver (.so, Khronos ICD .json, or .zip) via Android SAF
     * strictly inside private vault/drivers/<profile>/ (mounted read-only at /run/aegis/drivers/).
     * Enforces Zip-bomb entry count (<= 32) and total uncompressed byte cap (<= 64 MiB).
     */
    fun importDriverProfile(fileName: String, input: InputStream): String {
        val base = fileName.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('.')
            .ifBlank { "driver_${System.currentTimeMillis()}" }
        val rootCanon = driversRoot.canonicalFile
        val targetDir = File(rootCanon, base).canonicalFile
        if (targetDir.parentFile != rootCanon) {
            throw SecurityException("Invalid driver profile name: $base")
        }
        targetDir.deleteRecursively()
        targetDir.mkdirs()

        try {
            if (fileName.endsWith(".zip", ignoreCase = true)) {
                var entryCount = 0
                var totalBytes = 0L
                val buf = ByteArray(16384)
                ZipInputStream(input).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        entryCount++
                        if (entryCount > MAX_DRIVER_ZIP_ENTRIES) {
                            throw IllegalArgumentException("Driver zip exceeds max $MAX_DRIVER_ZIP_ENTRIES entries")
                        }
                        if (!entry.isDirectory) {
                            val leaf = File(entry.name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            if ((leaf.endsWith(".so") || leaf.endsWith(".json")) &&
                                !leaf.equals("meta.json", ignoreCase = true)
                            ) {
                                val outFile = File(targetDir, leaf).canonicalFile
                                if (outFile.parentFile != targetDir) {
                                    throw SecurityException("Zip slip detected for entry $leaf")
                                }
                                outFile.outputStream().use { out ->
                                    while (true) {
                                        val r = zis.read(buf)
                                        if (r <= 0) break
                                        totalBytes += r
                                        if (totalBytes > MAX_DRIVER_ZIP_BYTES) {
                                            throw IllegalArgumentException("Driver zip exceeds 64 MiB uncompressed limit")
                                        }
                                        out.write(buf, 0, r)
                                    }
                                }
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
                val outFile = File(targetDir, safeLeaf).canonicalFile
                if (outFile.parentFile != targetDir) {
                    throw SecurityException("Invalid driver filename")
                }
                var totalBytes = 0L
                val buf = ByteArray(16384)
                input.use { inp ->
                    outFile.outputStream().use { out ->
                        while (true) {
                            val r = inp.read(buf)
                            if (r <= 0) break
                            totalBytes += r
                            if (totalBytes > MAX_DRIVER_ZIP_BYTES) {
                                throw IllegalArgumentException("Driver file exceeds 64 MiB limit")
                            }
                            out.write(buf, 0, r)
                        }
                    }
                }
                outFile.setReadable(true, false)
                if (safeLeaf.endsWith(".so")) outFile.setExecutable(true, false)
            }
        } catch (e: Exception) {
            targetDir.deleteRecursively()
            throw e
        }

        targetDir.setReadable(true, false)
        targetDir.setExecutable(true, false)
        return base
    }

    fun deleteDriverProfile(profile: String) {
        driverProfileDir(profile)?.deleteRecursively()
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

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16384)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Download & SHA-256-verify official Alpine Linux 3.21.3 minirootfs for the native kernel ABI (aarch64/x86_64).
     */
    fun ensureAlpineMiniRootfs(onProgress: (String) -> Unit): File {
        val arch = deviceArch()
        val fileName = "alpine-minirootfs-3.21.3-$arch.tar.gz"
        val expectedSha = ALPINE_3_21_3_SHA256[arch]
            ?: throw IllegalStateException("Unsupported arch for Alpine 3.21.3: $arch")
        val outFile = File(cacheRoot, fileName)
        if (outFile.exists() && outFile.length() > 1_000_000L) {
            if (sha256Hex(outFile).equals(expectedSha, ignoreCase = true)) {
                onProgress("Using SHA-256 verified cached $fileName")
                return outFile
            }
            outFile.delete()
        }
        val urlStr = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/$arch/$fileName"
        onProgress("Downloading $fileName ($arch)...")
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
            val actualSha = sha256Hex(tmpFile)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                tmpFile.delete()
                throw SecurityException(
                    "SHA-256 verification failed for $fileName (expected=$expectedSha, got=$actualSha)"
                )
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress("Verified SHA-256 for $fileName (${outFile.length() / 1024} KB)")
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
