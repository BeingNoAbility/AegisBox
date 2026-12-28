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

data class DistroSpec(
    val id: String,
    val displayName: String,
    val defaultInstanceName: String,
    val approxSizeMb: Int,
    val page16kReady: Boolean,
    val description: String,
)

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
    val powerProfile: String = "balanced",
    val autoStart: Boolean = false,
    val enableSystemd: Boolean = false,
    val enableOciCtl: Boolean = false,
)

data class OciHealthCheckConfig(
    val testCmd: List<String> = emptyList(),
    val tcpPort: Int? = null,
    val intervalSecs: Int = 30,
    val timeoutSecs: Int = 10,
    val startPeriodSecs: Int = 0,
    val retries: Int = 3,
)

data class OciPodRecord(
    val podId: String,
    val name: String,
    val memberIds: List<Int> = emptyList(),
)

data class OciImageRecord(
    val id: String,
    val reference: String,
    val arch: String,
    val configDigest: String,
    val layerDigests: List<String>,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val env: List<String>,
    val workingDir: String,
    val user: String,
    val exposedPorts: List<Int>,
    val totalBytes: Long,
    val healthcheck: OciHealthCheckConfig? = null,
)

data class OciVolumeConfig(
    val name: String,
    val sizeGb: Int,
    val imagePath: String,
)

data class OciPortConfig(
    val hostPort: Int,
    val containerPort: Int,
    val protocol: String = "tcp", // "tcp" | "udp"
    val bindLan: Boolean = false, // false -> 127.0.0.1, true -> 0.0.0.0 (opt-in warning)
)

data class OciVolumeMountConfig(
    val volumeName: String,
    val targetPath: String,
    val readOnly: Boolean = false,
)

data class OciContainerConfig(
    val id: Int,
    val name: String,
    val imageRef: String,
    val sizeGb: Int,
    val imagePath: String,
    val hostSocketDir: String,
    val ociUidBase: Int,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val env: List<String>,
    val workingDir: String,
    val user: String,
    val networkMode: String = "isolated_net_ns", // "isolated_net_ns" | "host_with_warning"
    val ports: List<OciPortConfig> = emptyList(),
    val volumes: List<OciVolumeMountConfig> = emptyList(),
    val memoryLimitMb: Int = 512, // 0 = auto (65% RAM)
    val powerProfile: String = "server", // "server" | "balanced" | "performance"
    val restartPolicy: String = "no", // "no" | "on_failure" | "unless_stopped"
    val secretEnvKeys: List<String> = emptyList(), // values stored strictly in Keystore OciSecretStore!
    val manuallyStopped: Boolean = false, // Docker `unless-stopped` semantics across reboot
    val podId: String? = null, // M5a explicit Opt-In Pod shared NetNS
    val serviceName: String? = null, // M5a sibling DNS name inside Pod
    val healthcheck: OciHealthCheckConfig? = null, // M5a unified OCI/Compose HEALTHCHECK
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
        private const val LXC_SIMPLESTREAMS_URL = "https://images.linuxcontainers.org/streams/v1/images.json"

        val DISTRO_CATALOG: List<DistroSpec> = listOf(
            DistroSpec(
                id = "alpine_3_21",
                displayName = "Alpine Linux 3.21.3",
                defaultInstanceName = "alpine-host",
                approxSizeMb = 4,
                page16kReady = false,
                description = "Ultra-lightweight musl base (~3.5 MB, apk, fastest bring-up)",
            ),
            DistroSpec(
                id = "ubuntu_24_04",
                displayName = "Ubuntu 24.04.5 LTS",
                defaultInstanceName = "ubuntu-2404",
                approxSizeMb = 30,
                page16kReady = true,
                description = "Official Canonical Noble Base (glibc 2.39, apt, 16KB-ready)",
            ),
            DistroSpec(
                id = "debian_13_trixie",
                displayName = "Debian 13 Trixie",
                defaultInstanceName = "debian-trixie",
                approxSizeMb = 86,
                page16kReady = true,
                description = "Official LinuxContainers Debian 13 (glibc 2.41, apt, 16KB-ready)",
            ),
            DistroSpec(
                id = "debian_12_bookworm",
                displayName = "Debian 12 Bookworm",
                defaultInstanceName = "debian-bookworm",
                approxSizeMb = 90,
                page16kReady = false,
                description = "Stable Debian 12 LTS rootfs (glibc 2.36, apt)",
            ),
            DistroSpec(
                id = "arch_linux",
                displayName = "Arch Linux",
                defaultInstanceName = "arch-host",
                approxSizeMb = 171,
                page16kReady = true,
                description = "Rolling Arch Linux rootfs (pacman, latest Mesa/Turnip, 16KB-ready)",
            ),
        )

        // Official Alpine Linux 3.21.3 minirootfs SHA-256 digests (verified live from dl-cdn.alpinelinux.org)
        private val ALPINE_3_21_3_SHA256 = mapOf(
            "aarch64" to "ead8a4b37867bd19e7417dd078748e2312c0aea364403d96758d63ea8ff261ea",
            "x86_64" to "1a694899e406ce55d32334c47ac0b2efb6c06d7e878102d1840892ad44cd5239",
        )

        // Official Ubuntu 24.04.5 LTS Base SHA-256 digests (verified live from cdimage.ubuntu.com SHA256SUMS)
        private val UBUNTU_24_04_5_SHA256 = mapOf(
            "aarch64" to "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
            "x86_64" to "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86",
        )

        /**
         * Synthetic high UserId (2000..19999) + unassigned appId (8000..8099 < AID_APP_START 10000):
         * exempt from Android 15+ netd.c eBPF BACKGROUND_MATCH on private CLONE_NEWNET aegis0 TUN,
         * matching Rust `aegis_proto::oci_uid_block_for_instance`.
         */
        fun computeOciUidBase(instId: Int): Int {
            val slot = (instId - 100).coerceAtLeast(0) % 18_000
            return (2_000 + slot) * 100_000 + 8_000
        }
    }

    val vaultRoot: File = File(context.filesDir, "vault").apply { mkdirs() }
    val instancesRoot: File = File(vaultRoot, "instances").apply { mkdirs() }
    val driversRoot: File = File(vaultRoot, "drivers").apply { mkdirs() }
    val cacheRoot: File = File(vaultRoot, "cache").apply { mkdirs() }
    val ociCacheRoot: File = File(vaultRoot, "oci_cache").apply { mkdirs() }
    val ociBlobsDir: File = File(ociCacheRoot, "blobs/sha256").apply { mkdirs() }
    val volumesRoot: File = File(vaultRoot, "volumes").apply { mkdirs() }
    val runRoot: File = File(context.cacheDir, "run").apply { mkdirs() }
    private val manifestFile: File = File(vaultRoot, "instances.json")
    private val ociImagesFile: File = File(vaultRoot, "oci_images.json")
    private val ociVolumesFile: File = File(vaultRoot, "oci_volumes.json")
    private val ociContainersFile: File = File(vaultRoot, "oci_containers.json")
    private val ociPodsFile: File = File(vaultRoot, "oci_pods.json")
    private val ociMirrorsFile: File = File(vaultRoot, "oci_mirrors.json")
    private val settingsFile: File = File(vaultRoot, "settings.json")
    private val bootGuardFile: File = File(vaultRoot, "boot_guard.json")

    fun controlSocketPath(): String = File(runRoot, "ctrl.sock").absolutePath

    fun instanceSocketDir(id: Int): File = File(runRoot, "ct_$id").apply { mkdirs() }

    fun newPtySocketPath(seq: Int): String = File(runRoot, "pty_$seq.sock").absolutePath

    fun newBackupSocketPath(seq: Int): String = File(runRoot, "backup_$seq.sock").absolutePath

    fun displaySocketPath(id: Int): String = File(instanceSocketDir(id), "display.sock").absolutePath

    fun audioSocketPath(id: Int): String = File(instanceSocketDir(id), "pulse.sock").absolutePath

    fun deltaImageFile(id: Int): File = File(instancesRoot, "inst_$id/delta.img")

    fun ociLogFile(id: Int): File = File(instanceSocketDir(id), "oci.log")

    fun ociBlobFile(digest: String): File {
        val hex = digest.removePrefix("sha256:").lowercase()
        return File(ociBlobsDir, hex)
    }

    fun volumeImageFile(name: String): File = File(volumesRoot, "$name.img")

    fun allocateOciUidBase(instId: Int): Int = computeOciUidBase(instId)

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

    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /* ==================== Global Settings & 2-Strike Boot Circuit Breaker ==================== */

    @Synchronized
    private fun loadSettingsJson(): JSONObject {
        if (!settingsFile.exists()) return JSONObject()
        return runCatching { JSONObject(settingsFile.readText()) }.getOrElse { JSONObject() }
    }

    @Synchronized
    private fun saveSettingsJson(obj: JSONObject) {
        atomicWriteText(settingsFile, obj.toString(2))
    }

    fun getScreenOffFreezeDelaySec(): Int = loadSettingsJson().optInt("screenOffFreezeDelaySec", 60)

    fun setScreenOffFreezeDelaySec(sec: Int) {
        val obj = loadSettingsJson()
        obj.put("screenOffFreezeDelaySec", sec)
        saveSettingsJson(obj)
    }

    fun isBootAutoStartGlobalEnabled(): Boolean = loadSettingsJson().optBoolean("bootAutoStartEnabled", false)

    fun setBootAutoStartGlobalEnabled(enabled: Boolean) {
        val obj = loadSettingsJson()
        obj.put("bootAutoStartEnabled", enabled)
        saveSettingsJson(obj)
    }

    @Synchronized
    private fun loadBootGuardJson(): JSONObject {
        if (!bootGuardFile.exists()) return JSONObject()
        return runCatching { JSONObject(bootGuardFile.readText()) }.getOrElse { JSONObject() }
    }

    /**
     * Records a boot auto-start attempt with a true 2-strike circuit breaker:
     * - Attempt 1 (prev=0 -> 1): allowed (`true`).
     * - Attempt 2 (prev=1 -> 2): allowed (`true`).
     * - Attempt 3 (prev>=2 without `markBootHealthy()`): trips breaker, disables global auto-start, returns `false`!
     */
    @Synchronized
    fun recordBootAttempt(): Boolean {
        val obj = loadBootGuardJson()
        val prev = obj.optInt("consecutiveUnconfirmed", 0)
        if (obj.optBoolean("tripped", false) || prev >= 2) {
            obj.put("tripped", true)
            setBootAutoStartGlobalEnabled(false)
            atomicWriteText(bootGuardFile, obj.toString(2))
            return false
        }
        obj.put("consecutiveUnconfirmed", prev + 1)
        obj.put("lastAttemptMs", System.currentTimeMillis())
        atomicWriteText(bootGuardFile, obj.toString(2))
        return true
    }

    @Synchronized
    fun markBootHealthy() {
        val obj = loadBootGuardJson()
        obj.put("consecutiveUnconfirmed", 0)
        obj.put("tripped", false)
        obj.put("lastHealthyMs", System.currentTimeMillis())
        atomicWriteText(bootGuardFile, obj.toString(2))
    }

    fun isBootCircuitBreakerTripped(): Boolean = loadBootGuardJson().optBoolean("tripped", false)

    @Synchronized
    fun resetBootCircuitBreaker() {
        val obj = JSONObject()
            .put("consecutiveUnconfirmed", 0)
            .put("tripped", false)
        atomicWriteText(bootGuardFile, obj.toString(2))
    }

    /* ==================== Instance Manifest Management ==================== */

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
                    powerProfile = o.optString("powerProfile", "balanced"),
                    autoStart = o.optBoolean("autoStart", false),
                    enableSystemd = o.optBoolean("enableSystemd", false),
                    enableOciCtl = o.optBoolean("enableOciCtl", false),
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
                    put("powerProfile", c.powerProfile)
                    put("autoStart", c.autoStart)
                    put("enableSystemd", c.enableSystemd)
                    put("enableOciCtl", c.enableOciCtl)
                }
            )
        }
        // Atomic write: temp file -> fsync -> rename so mid-crash power loss never truncates instances.json!
        atomicWriteText(manifestFile, arr.toString(2))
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

    fun updateInstancePowerProfile(id: Int, powerProfile: String) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(powerProfile = powerProfile) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceAutoStart(id: Int, autoStart: Boolean) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(autoStart = autoStart) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceSystemd(id: Int, enableSystemd: Boolean) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(enableSystemd = enableSystemd) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceOciCtl(id: Int, enableOciCtl: Boolean) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(enableOciCtl = enableOciCtl) else cfg
        }
        saveConfigs(updated)
    }

    /* ==================== External GPU Driver Profiles ==================== */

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

    /* ==================== Sparse Image Allocation & Restore Staging ==================== */

    /**
     * Create a new instance entry and sparsely pre-size `rootfs.img` from the unprivileged App process!
     */
    @Synchronized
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

    /**
     * Pre-allocates an App-owned sparse `rootfs.img` slot for streaming `.abox` restore WITHOUT adding
     * it to `instances.json` yet — call `commitRestoredSlot` on success or `discardRestoreSlot` on error!
     */
    @Synchronized
    fun prepareRestoreSlot(): Pair<Int, File> {
        val existing = listConfigs()
        var nextId = (existing.maxOfOrNull { it.id } ?: 0) + 1
        while (File(instancesRoot, "inst_$nextId").exists()) {
            nextId++
        }
        val instDir = File(instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(4096L)
        }
        return nextId to imgFile
    }

    @Synchronized
    fun commitRestoredSlot(id: Int, manifest: JSONObject): InstanceConfig {
        val existing = listConfigs()
        val imgFile = File(instancesRoot, "inst_$id/rootfs.img")
        val logicalGb = ((manifest.optLong("rootfs_logical_bytes", 4L * 1024L * 1024L * 1024L) +
            (1024L * 1024L * 1024L - 1)) / (1024L * 1024L * 1024L)).toInt().coerceAtLeast(1)
        fun sanitizeLabel(raw: String, fallback: String): String =
            raw.filter { it >= ' ' && it != '\u007F' }.trim().take(64).ifBlank { fallback }
        val rawName = sanitizeLabel(manifest.optString("name", "restored-$id"), "restored-$id")
        val rawDistro = sanitizeLabel(manifest.optString("distro", "Restored Linux"), "Restored Linux")
        val uniqueName = if (existing.any { it.name == rawName }) "${rawName}-restored-$id" else rawName
        val allowedGpu = setOf("auto", "track1_adreno_turnip", "track2_virgl_venus", "track3_software")
        val allowedSudo = setOf("passwordless", "require_token", "disabled")
        val safeGpu = manifest.optString("gpu_mode", "auto").takeIf { it in allowedGpu } ?: "auto"
        val safeSudo = manifest.optString("sudo_policy", "passwordless").takeIf { it in allowedSudo } ?: "passwordless"
        val cfg = InstanceConfig(
            id = id,
            name = uniqueName,
            distro = rawDistro,
            sizeGb = manifest.optInt("size_gb", logicalGb).coerceIn(1, 128),
            imagePath = imgFile.absolutePath,
            deltaImagePath = deltaImageFile(id).absolutePath,
            hasCheckpoint = false,
            hostSocketDir = instanceSocketDir(id).absolutePath,
            gpuMode = safeGpu,
            sudoPolicy = safeSudo,
        )
        saveConfigs(existing + cfg)
        return cfg
    }

    fun discardRestoreSlot(id: Int) {
        File(instancesRoot, "inst_$id").deleteRecursively()
        File(runRoot, "ct_$id").deleteRecursively()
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
        ociCacheRoot.mkdirs()
        ociBlobsDir.mkdirs()
        volumesRoot.mkdirs()
        runRoot.mkdirs()
    }

    /* ==================== M4 (v1.1) OCI Images, Named Volumes & OCI Containers ==================== */

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { arr.optString(it, "") }
    }

    private fun jsonArrayToInts(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { arr.optInt(it) }
    }

    private fun parseHealthCheckJson(o: JSONObject?): OciHealthCheckConfig? {
        if (o == null) return null
        val cmd = jsonArrayToStrings(o.optJSONArray("testCmd"))
        val tcp = if (o.isNull("tcpPort")) null else o.optInt("tcpPort").takeIf { it in 1..65535 }
        if (cmd.isEmpty() && tcp == null) return null
        return OciHealthCheckConfig(
            testCmd = cmd,
            tcpPort = tcp,
            intervalSecs = o.optInt("intervalSecs", 30).coerceIn(5, 300),
            timeoutSecs = o.optInt("timeoutSecs", 10).coerceIn(1, 60),
            startPeriodSecs = o.optInt("startPeriodSecs", 0).coerceIn(0, 600),
            retries = o.optInt("retries", 3).coerceIn(1, 20),
        )
    }

    private fun healthCheckToJson(hc: OciHealthCheckConfig?): JSONObject? {
        if (hc == null) return null
        return JSONObject().apply {
            put("testCmd", JSONArray(hc.testCmd))
            if (hc.tcpPort != null) put("tcpPort", hc.tcpPort) else put("tcpPort", JSONObject.NULL)
            put("intervalSecs", hc.intervalSecs)
            put("timeoutSecs", hc.timeoutSecs)
            put("startPeriodSecs", hc.startPeriodSecs)
            put("retries", hc.retries)
        }
    }

    fun listOciImages(): List<OciImageRecord> {
        if (!ociImagesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(ociImagesFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                OciImageRecord(
                    id = o.getString("id"),
                    reference = o.getString("reference"),
                    arch = o.optString("arch", "arm64"),
                    configDigest = o.optString("configDigest", ""),
                    layerDigests = jsonArrayToStrings(o.optJSONArray("layerDigests")),
                    entrypoint = jsonArrayToStrings(o.optJSONArray("entrypoint")),
                    cmd = jsonArrayToStrings(o.optJSONArray("cmd")),
                    env = jsonArrayToStrings(o.optJSONArray("env")),
                    workingDir = o.optString("workingDir", ""),
                    user = o.optString("user", ""),
                    exposedPorts = jsonArrayToInts(o.optJSONArray("exposedPorts")),
                    totalBytes = o.optLong("totalBytes", 0L),
                    healthcheck = parseHealthCheckJson(o.optJSONObject("healthcheck")),
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciImages(list: List<OciImageRecord>) {
        val arr = JSONArray()
        for (img in list) {
            arr.put(
                JSONObject().apply {
                    put("id", img.id)
                    put("reference", img.reference)
                    put("arch", img.arch)
                    put("configDigest", img.configDigest)
                    put("layerDigests", JSONArray(img.layerDigests))
                    put("entrypoint", JSONArray(img.entrypoint))
                    put("cmd", JSONArray(img.cmd))
                    put("env", JSONArray(img.env))
                    put("workingDir", img.workingDir)
                    put("user", img.user)
                    put("exposedPorts", JSONArray(img.exposedPorts))
                    put("totalBytes", img.totalBytes)
                    healthCheckToJson(img.healthcheck)?.let { put("healthcheck", it) }
                }
            )
        }
        atomicWriteText(ociImagesFile, arr.toString(2))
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
            (img.layerDigests + img.configDigest).map { it.removePrefix("sha256:").lowercase() }
        }.toSet()
        ociBlobsDir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.endsWith(".part") && f.name !in keepHexes) {
                runCatching { f.delete() }
            }
        }
    }

    fun listOciVolumes(): List<OciVolumeConfig> {
        if (!ociVolumesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(ociVolumesFile.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val name = o.getString("name")
                val f = volumeImageFile(name)
                if (!f.exists()) null
                else OciVolumeConfig(
                    name = name,
                    sizeGb = o.optInt("sizeGb", 1),
                    imagePath = f.absolutePath,
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciVolumes(list: List<OciVolumeConfig>) {
        val arr = JSONArray()
        for (v in list) {
            arr.put(
                JSONObject().apply {
                    put("name", v.name)
                    put("sizeGb", v.sizeGb)
                }
            )
        }
        atomicWriteText(ociVolumesFile, arr.toString(2))
    }

    @Synchronized
    fun allocateNamedVolume(rawName: String, sizeGb: Int = 1): OciVolumeConfig {
        val name = rawName.trim()
        if (!Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$").matches(name)) {
            throw IllegalArgumentException("Volume name must match [a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")
        }
        val existing = listOciVolumes()
        if (existing.any { it.name == name }) {
            throw IllegalArgumentException("Volume '$name' already exists")
        }
        val safeGb = sizeGb.coerceIn(1, 32)
        val imgFile = volumeImageFile(name)
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
        }
        val cfg = OciVolumeConfig(name = name, sizeGb = safeGb, imagePath = imgFile.absolutePath)
        saveOciVolumes(existing + cfg)
        return cfg
    }

    @Synchronized
    fun deleteNamedVolume(name: String) {
        saveOciVolumes(listOciVolumes().filterNot { it.name == name })
        runCatching { volumeImageFile(name).delete() }
    }

    fun listOciContainers(): List<OciContainerConfig> {
        if (!ociContainersFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(ociContainersFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val id = o.getInt("id")
                val portsArr = o.optJSONArray("ports") ?: JSONArray()
                val ports = (0 until portsArr.length()).map { pi ->
                    val po = portsArr.getJSONObject(pi)
                    OciPortConfig(
                        hostPort = po.getInt("hostPort"),
                        containerPort = po.getInt("containerPort"),
                        protocol = po.optString("protocol", "tcp").lowercase().takeIf { it == "udp" } ?: "tcp",
                        bindLan = po.optBoolean("bindLan", false),
                    )
                }
                val volsArr = o.optJSONArray("volumes") ?: JSONArray()
                val vols = (0 until volsArr.length()).map { vi ->
                    val vo = volsArr.getJSONObject(vi)
                    OciVolumeMountConfig(
                        volumeName = vo.getString("volumeName"),
                        targetPath = vo.getString("targetPath"),
                        readOnly = vo.optBoolean("readOnly", false),
                    )
                }
                OciContainerConfig(
                    id = id,
                    name = o.getString("name"),
                    imageRef = o.optString("imageRef", "oci"),
                    sizeGb = o.optInt("sizeGb", 2),
                    imagePath = File(instancesRoot, "inst_$id/rootfs.img").absolutePath,
                    hostSocketDir = instanceSocketDir(id).absolutePath,
                    ociUidBase = o.optInt("ociUidBase", allocateOciUidBase(id)),
                    entrypoint = jsonArrayToStrings(o.optJSONArray("entrypoint")),
                    cmd = jsonArrayToStrings(o.optJSONArray("cmd")),
                    env = jsonArrayToStrings(o.optJSONArray("env")),
                    workingDir = o.optString("workingDir", ""),
                    user = o.optString("user", ""),
                    networkMode = o.optString("networkMode", "isolated_net_ns"),
                    ports = ports,
                    volumes = vols,
                    memoryLimitMb = o.optInt("memoryLimitMb", 512),
                    powerProfile = o.optString("powerProfile", "server"),
                    restartPolicy = o.optString("restartPolicy", "no"),
                    secretEnvKeys = jsonArrayToStrings(o.optJSONArray("secretEnvKeys")),
                    manuallyStopped = o.optBoolean("manuallyStopped", false),
                    podId = if (o.isNull("podId")) null else o.optString("podId").takeIf { it.isNotBlank() },
                    serviceName = if (o.isNull("serviceName")) null else o.optString("serviceName").takeIf { it.isNotBlank() },
                    healthcheck = parseHealthCheckJson(o.optJSONObject("healthcheck")),
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveOciContainers(list: List<OciContainerConfig>) {
        val arr = JSONArray()
        for (c in list) {
            val portsArr = JSONArray()
            for (p in c.ports) {
                portsArr.put(
                    JSONObject()
                        .put("hostPort", p.hostPort)
                        .put("containerPort", p.containerPort)
                        .put("protocol", p.protocol)
                        .put("bindLan", p.bindLan)
                )
            }
            val volsArr = JSONArray()
            for (v in c.volumes) {
                volsArr.put(
                    JSONObject()
                        .put("volumeName", v.volumeName)
                        .put("targetPath", v.targetPath)
                        .put("readOnly", v.readOnly)
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("imageRef", c.imageRef)
                    put("sizeGb", c.sizeGb)
                    put("ociUidBase", c.ociUidBase)
                    put("entrypoint", JSONArray(c.entrypoint))
                    put("cmd", JSONArray(c.cmd))
                    put("env", JSONArray(c.env))
                    put("workingDir", c.workingDir)
                    put("user", c.user)
                    put("networkMode", c.networkMode)
                    put("ports", portsArr)
                    put("volumes", volsArr)
                    put("memoryLimitMb", c.memoryLimitMb)
                    put("powerProfile", c.powerProfile)
                    put("restartPolicy", c.restartPolicy)
                    put("secretEnvKeys", JSONArray(c.secretEnvKeys))
                    put("manuallyStopped", c.manuallyStopped)
                    if (!c.podId.isNullOrBlank()) put("podId", c.podId)
                    if (!c.serviceName.isNullOrBlank()) put("serviceName", c.serviceName)
                    healthCheckToJson(c.healthcheck)?.let { put("healthcheck", it) }
                }
            )
        }
        atomicWriteText(ociContainersFile, arr.toString(2))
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
        while (File(instancesRoot, "inst_$nextId").exists()) {
            nextId++
        }
        val instDir = File(instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        val safeGb = sizeGb.coerceIn(1, 32)
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
        }
        val safeName = name.trim().ifBlank {
            image.reference.substringBefore(':').substringAfterLast('/').replace(Regex("[^a-zA-Z0-9._-]"), "-") + "-$nextId"
        }
        val effectiveCmd = if (overrideCmd.isNotEmpty()) overrideCmd else image.cmd
        val effectiveEntrypoint = when {
            overrideEntrypoint != null -> overrideEntrypoint
            overrideCmd.isNotEmpty() -> emptyList()
            else -> image.entrypoint
        }
        val safePower = if (powerProfile in setOf("server", "balanced", "performance")) powerProfile else "server"
        val safeRestart = if (restartPolicy in setOf("no", "on_failure", "unless_stopped")) restartPolicy else "no"
        val cfg = OciContainerConfig(
            id = nextId,
            name = safeName,
            imageRef = image.reference,
            sizeGb = safeGb,
            imagePath = imgFile.absolutePath,
            hostSocketDir = instanceSocketDir(nextId).absolutePath,
            ociUidBase = allocateOciUidBase(nextId),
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

    fun listOciPods(): List<OciPodRecord> {
        if (!ociPodsFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(ociPodsFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                OciPodRecord(
                    podId = o.getString("podId"),
                    name = o.optString("name", o.getString("podId")),
                    memberIds = jsonArrayToInts(o.optJSONArray("memberIds")),
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveOrReplaceOciPod(record: OciPodRecord) {
        val list = listOciPods().filterNot { it.podId == record.podId } + record
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("podId", p.podId)
                    .put("name", p.name)
                    .put("memberIds", JSONArray(p.memberIds))
            )
        }
        atomicWriteText(ociPodsFile, arr.toString(2))
    }

    @Synchronized
    fun deleteOciPod(podId: String) {
        val list = listOciPods().filterNot { it.podId == podId }
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("podId", p.podId)
                    .put("name", p.name)
                    .put("memberIds", JSONArray(p.memberIds))
            )
        }
        atomicWriteText(ociPodsFile, arr.toString(2))
    }

    @Synchronized
    fun removeMemberFromOciPods(memberId: Int) {
        val cur = listOciPods()
        if (cur.none { memberId in it.memberIds }) return
        val updated = cur.mapNotNull { p ->
            val rem = p.memberIds.filterNot { it == memberId }
            if (rem.isEmpty()) null else p.copy(memberIds = rem)
        }
        val arr = JSONArray()
        for (p in updated) {
            arr.put(
                JSONObject()
                    .put("podId", p.podId)
                    .put("name", p.name)
                    .put("memberIds", JSONArray(p.memberIds))
            )
        }
        atomicWriteText(ociPodsFile, arr.toString(2))
    }

    @Synchronized
    fun updateOciContainerConfig(updated: OciContainerConfig) {
        val list = listOciContainers().map { if (it.id == updated.id) updated else it }
        saveOciContainers(list)
    }

    @Synchronized
    fun setOciContainerManuallyStopped(id: Int, stopped: Boolean) {
        val list = listOciContainers().map { if (it.id == id) it.copy(manuallyStopped = stopped) else it }
        saveOciContainers(list)
    }

    /**
     * Atomically prepare a fresh sparse `rootfs.img` for upgrading/recreating an OCI container while
     * keeping Named Volumes intact AND backing up the old `rootfs.img` -> `rootfs.img.bak` so any
     * formatting/layer failure restores the original working image losslessly!
     */
    @Synchronized
    fun beginRecreateOciRootfs(id: Int, sizeGb: Int): Pair<File, File?> {
        val instDir = File(instancesRoot, "inst_$id").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        val bakFile = File(instDir, "rootfs.img.bak")
        if (bakFile.exists()) bakFile.delete()
        val hasBak = if (imgFile.exists()) {
            if (!imgFile.renameTo(bakFile)) {
                throw java.io.IOException("Failed to stage backup of existing rootfs.img before recreate")
            }
            true
        } else {
            false
        }
        val safeGb = sizeGb.coerceIn(1, 32)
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
        val instDir = File(instancesRoot, "inst_$id")
        val imgFile = File(instDir, "rootfs.img")
        runCatching { imgFile.delete() }
        if (bakFile != null && bakFile.exists()) {
            runCatching { bakFile.renameTo(imgFile) }
        }
    }

    fun listOciMirrors(): List<String> {
        if (!ociMirrorsFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(ociMirrorsFile.readText())
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i, "").trim().takeIf { it.isNotEmpty() }
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun saveOciMirrors(rawMirrors: List<String>) {
        val cleaned = rawMirrors.mapNotNull { raw ->
            val h = raw.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
                .lowercase()
            if (h.isEmpty() || h.contains('/') || h.contains('?') || h.contains('#') || h.contains('@') || h.any { it <= ' ' }) {
                null
            } else {
                h
            }
        }.distinct().take(8)
        val arr = JSONArray()
        cleaned.forEach { arr.put(it) }
        atomicWriteText(ociMirrorsFile, arr.toString(2))
    }

    @Synchronized
    fun deleteOciContainerFiles(id: Int) {
        saveOciContainers(listOciContainers().filterNot { it.id == id })
        File(instancesRoot, "inst_$id").deleteRecursively()
        File(runRoot, "ct_$id").deleteRecursively()
    }

    /* ==================== Multi-Distro Verified HTTPS Downloads ==================== */

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32768)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun downloadVerifiedFile(
        urlStr: String,
        fileName: String,
        expectedSha256: String,
        label: String,
        onProgress: (String) -> Unit,
    ): File {
        val outFile = File(cacheRoot, fileName)
        if (outFile.exists() && outFile.length() > 1_000_000L) {
            if (sha256Hex(outFile).equals(expectedSha256, ignoreCase = true)) {
                onProgress("Using SHA-256 verified cached $fileName")
                return outFile
            }
            outFile.delete()
        }

        if (cacheRoot.usableSpace < 512L * 1024L * 1024L) {
            throw IllegalStateException("Insufficient free space on /data to cache $label (< 512 MiB)")
        }

        val tmpFile = File(cacheRoot, "$fileName.part")
        onProgress("Downloading $label...")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} downloading $urlStr")
            }
            val contentLength = conn.contentLengthLong
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var downloaded = 0L
            var lastReportMs = 0L
            conn.inputStream.use { inp ->
                tmpFile.outputStream().use { out ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 400L) {
                            lastReportMs = now
                            val mb = downloaded / (1024.0 * 1024.0)
                            if (contentLength > 0L) {
                                val pct = ((downloaded * 100L) / contentLength).coerceIn(0, 100)
                                val totMb = contentLength / (1024.0 * 1024.0)
                                onProgress(
                                    String.format(
                                        java.util.Locale.US,
                                        "Downloading %s: %d%% (%.1f / %.1f MB)",
                                        label,
                                        pct,
                                        mb,
                                        totMb
                                    )
                                )
                            } else {
                                onProgress(
                                    String.format(java.util.Locale.US, "Downloading %s: %.1f MB", label, mb)
                                )
                            }
                        }
                    }
                }
            }
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                tmpFile.delete()
                throw SecurityException(
                    "SHA-256 verification failed for $fileName (expected=$expectedSha256, got=$actualSha)"
                )
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress("Verified SHA-256 for $label (${outFile.length() / (1024 * 1024)} MB)")
            return outFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Resolve latest official LinuxContainers SimpleStreams `.tar.xz` URL & SHA-256 over HTTPS
     * for Debian 13 Trixie, Debian 12 Bookworm, or Arch Linux.
     */
    private fun resolveLxcSimpleStreams(
        productKey: String,
        onProgress: (String) -> Unit,
    ): Triple<String, String, String> {
        onProgress("Querying official LinuxContainers SimpleStreams index...")
        val conn = (URL(LXC_SIMPLESTREAMS_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        val body = try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} fetching SimpleStreams index")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(body)
        val products = root.getJSONObject("products")
        val prod = products.optJSONObject(productKey)
            ?: throw IllegalStateException("Product '$productKey' not found in LinuxContainers index")
        val versions = prod.getJSONObject("versions")
        val latestVer = versions.keys().asSequence().sorted().lastOrNull()
            ?: throw IllegalStateException("No builds available for $productKey")
        val items = versions.getJSONObject(latestVer).getJSONObject("items")
        val rootfsItem = items.optJSONObject("root.tar.xz")
            ?: throw IllegalStateException("root.tar.xz missing for $productKey/$latestVer")
        val relPath = rootfsItem.getString("path")
        if (!relPath.startsWith("images/") || relPath.contains("..") || relPath.contains("://")) {
            throw SecurityException("Suspicious SimpleStreams path rejected: $relPath")
        }
        val sha256 = rootfsItem.getString("sha256")
        if (!Regex("^[0-9a-fA-F]{64}$").matches(sha256)) {
            throw SecurityException("Invalid SHA-256 digest in SimpleStreams index")
        }
        val url = "https://images.linuxcontainers.org/$relPath"
        val prefix = "${productKey.replace(':', '_')}_"
        val safeName = "${prefix}${latestVer.replace(':', '_')}_rootfs.tar.xz"
        // Prune stale older cached tarballs for the same distro product so vault/cache never grows unboundedly
        cacheRoot.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && f.name != safeName && f.name.endsWith("_rootfs.tar.xz")) {
                runCatching { f.delete() }
            }
        }
        return Triple(url, safeName, sha256)
    }

    /**
     * Download & SHA-256-verify any supported official distro in [DISTRO_CATALOG] for the native kernel ABI.
     */
    fun downloadAndVerifyDistro(distroId: String, onProgress: (String) -> Unit): Pair<DistroSpec, File> {
        val spec = DISTRO_CATALOG.firstOrNull { it.id == distroId }
            ?: throw IllegalArgumentException("Unknown distro id: $distroId")
        val arch = deviceArch()
        val debArch = if (arch == "aarch64") "arm64" else "amd64"

        val file = when (distroId) {
            "alpine_3_21" -> {
                val fileName = "alpine-minirootfs-3.21.3-$arch.tar.gz"
                val sha = ALPINE_3_21_3_SHA256[arch]
                    ?: throw IllegalStateException("Unsupported arch for Alpine: $arch")
                val url = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/$arch/$fileName"
                downloadVerifiedFile(url, fileName, sha, spec.displayName, onProgress)
            }
            "ubuntu_24_04" -> {
                val fileName = "ubuntu-base-24.04.5-base-$debArch.tar.gz"
                val sha = UBUNTU_24_04_5_SHA256[arch]
                    ?: throw IllegalStateException("Unsupported arch for Ubuntu 24.04: $arch")
                val url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/$fileName"
                downloadVerifiedFile(url, fileName, sha, spec.displayName, onProgress)
            }
            "debian_13_trixie" -> {
                val (url, fileName, sha) = resolveLxcSimpleStreams("debian:trixie:$debArch:default", onProgress)
                downloadVerifiedFile(url, fileName, sha, spec.displayName, onProgress)
            }
            "debian_12_bookworm" -> {
                val (url, fileName, sha) = resolveLxcSimpleStreams("debian:bookworm:$debArch:default", onProgress)
                downloadVerifiedFile(url, fileName, sha, spec.displayName, onProgress)
            }
            "arch_linux" -> {
                val (url, fileName, sha) = resolveLxcSimpleStreams("archlinux:current:$debArch:default", onProgress)
                downloadVerifiedFile(url, fileName, sha, spec.displayName, onProgress)
            }
            else -> throw IllegalArgumentException("Unsupported distro: $distroId")
        }
        return spec to file
    }

    /** Backwards-compatible helper for Quick Alpine button & UI automation. */
    fun ensureAlpineMiniRootfs(onProgress: (String) -> Unit): File =
        downloadAndVerifyDistro("alpine_3_21", onProgress).second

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
