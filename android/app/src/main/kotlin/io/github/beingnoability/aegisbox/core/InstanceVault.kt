package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.encodeToString
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.ZipInputStream

/**
 * Manages desktop Linux instance manifests, global runtime settings, the 2-strike boot
 * auto-start circuit breaker, external GPU driver profiles, sparse ext4 allocations,
 * OverlayFS checkpoints, and `.abox` restore slots inside `vault/`.
 */
class InstanceVault(private val paths: VaultPaths) {
    companion object {
        const val OFFICIAL_TURNIP_PROFILE_ID = TurnipRuntimeDownloader.OFFICIAL_TURNIP_PROFILE_ID
        private const val MAX_DRIVER_ZIP_ENTRIES = 32
        private const val MAX_DRIVER_ZIP_BYTES = 64L * 1024L * 1024L // 64 MiB uncompressed cap
        private val AUTO_TURNIP_GPU_MODES = setOf("auto", "track1_adreno_turnip")
        private val ALLOWED_GPU_MODES = setOf(
            "auto",
            "track1_adreno_turnip",
            "track2_virgl_venus",
            "track3_software",
        )
        private val ALLOWED_SUDO_POLICIES = setOf("passwordless", "require_token", "disabled")
        private val ALLOWED_THEME_MODES = setOf("system", "light", "dark")
        private val ALLOWED_NETWORK_MODES = setOf("transparent", "host_shared")

        fun normalizeNetworkMode(mode: String): String =
            mode.trim().lowercase().takeIf { it in ALLOWED_NETWORK_MODES } ?: "transparent"
    }

    /* ==================== Global Settings & 2-Strike Boot Circuit Breaker ==================== */

    @Synchronized
    private fun loadSettings(): VaultSettings {
        if (!paths.settingsFile.exists()) return VaultSettings()
        return runCatching {
            AegisJson.decodeFromString<VaultSettings>(paths.settingsFile.readText(Charsets.UTF_8))
        }.getOrElse { VaultSettings() }
    }

    @Synchronized
    private fun saveSettings(settings: VaultSettings) {
        paths.atomicWriteText(paths.settingsFile, AegisJson.encodeToString(settings))
    }

    fun getScreenOffFreezeDelaySec(): Int = loadSettings().screenOffFreezeDelaySec

    fun setScreenOffFreezeDelaySec(sec: Int) {
        saveSettings(loadSettings().copy(screenOffFreezeDelaySec = sec))
    }

    fun isBootAutoStartGlobalEnabled(): Boolean = loadSettings().bootAutoStartEnabled

    fun setBootAutoStartGlobalEnabled(enabled: Boolean) {
        saveSettings(loadSettings().copy(bootAutoStartEnabled = enabled))
    }

    fun getThemeMode(): String =
        loadSettings().themeMode.takeIf { it in ALLOWED_THEME_MODES } ?: "system"

    fun setThemeMode(mode: String) {
        val safe = mode.takeIf { it in ALLOWED_THEME_MODES } ?: "system"
        saveSettings(loadSettings().copy(themeMode = safe))
    }

    fun getVaultSettings(): VaultSettings = loadSettings()

    @Synchronized
    fun updateVaultSettings(transform: (VaultSettings) -> VaultSettings): VaultSettings {
        val updated = transform(loadSettings())
        val sanitized = updated.copy(
            themeMode = updated.themeMode.takeIf { it in ALLOWED_THEME_MODES } ?: "system",
            desktopTouchSensitivity = updated.desktopTouchSensitivity
                .takeIf { it.isFinite() }?.coerceIn(0.4f, 2.5f) ?: 1.0f,
            defaultDistroMirrorId = DistroMirrorCatalog.normalizePresetId(updated.defaultDistroMirrorId),
        )
        saveSettings(sanitized)
        return sanitized
    }

    @Synchronized
    private fun loadBootGuard(): BootGuardState {
        if (!paths.bootGuardFile.exists()) return BootGuardState()
        return runCatching {
            AegisJson.decodeFromString<BootGuardState>(paths.bootGuardFile.readText(Charsets.UTF_8))
        }.getOrElse { BootGuardState() }
    }

    @Synchronized
    private fun saveBootGuard(state: BootGuardState) {
        paths.atomicWriteText(paths.bootGuardFile, AegisJson.encodeToString(state))
    }

    /**
     * Records a boot auto-start attempt with a true 2-strike circuit breaker:
     * - Attempt 1 (prev=0 -> 1): allowed (`true`).
     * - Attempt 2 (prev=1 -> 2): allowed (`true`).
     * - Attempt 3 (prev>=2 without `markBootHealthy()`): trips breaker, disables global auto-start, returns `false`!
     */
    @Synchronized
    fun recordBootAttempt(nowMs: Long = System.currentTimeMillis()): Boolean {
        val state = loadBootGuard()
        if (state.tripped || state.consecutiveUnconfirmed >= 2) {
            setBootAutoStartGlobalEnabled(false)
            saveBootGuard(state.copy(tripped = true))
            return false
        }
        saveBootGuard(
            state.copy(
                consecutiveUnconfirmed = state.consecutiveUnconfirmed + 1,
                lastAttemptMs = nowMs,
            )
        )
        return true
    }

    @Synchronized
    fun markBootHealthy(nowMs: Long = System.currentTimeMillis()) {
        val state = loadBootGuard()
        saveBootGuard(
            state.copy(
                consecutiveUnconfirmed = 0,
                tripped = false,
                lastHealthyMs = nowMs,
            )
        )
    }

    fun isBootCircuitBreakerTripped(): Boolean = loadBootGuard().tripped

    @Synchronized
    fun resetBootCircuitBreaker() {
        saveBootGuard(BootGuardState(consecutiveUnconfirmed = 0, tripped = false))
    }

    /* ==================== Instance Manifest Management ==================== */

    fun listConfigs(): List<InstanceConfig> {
        if (!paths.manifestFile.exists()) return emptyList()
        return runCatching {
            val raw = AegisJson.decodeFromString<List<InstanceConfig>>(
                paths.manifestFile.readText(Charsets.UTF_8)
            )
            raw.map { cfg ->
                val deltaFile = paths.deltaImageFile(cfg.id)
                cfg.copy(
                    imagePath = paths.instanceImageFile(cfg.id).absolutePath,
                    deltaImagePath = deltaFile.absolutePath,
                    hasCheckpoint = deltaFile.exists() && deltaFile.length() > 0L,
                    hostSocketDir = paths.instanceSocketDir(cfg.id).absolutePath,
                    networkMode = normalizeNetworkMode(cfg.networkMode),
                )
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    private fun saveConfigs(list: List<InstanceConfig>) {
        // Atomic write: temp file -> fsync -> rename so mid-crash power loss never truncates instances.json!
        paths.atomicWriteText(paths.manifestFile, AegisJson.encodeToString(list))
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

    fun updateInstanceOciCtl(id: Int, enableOciCtl: Boolean) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(enableOciCtl = enableOciCtl) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceSizeGb(id: Int, newSizeGb: Int) {
        val safe = newSizeGb.coerceIn(DiskStorageStats.LINUX_MIN_GB, DiskStorageStats.LINUX_MAX_GB)
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(sizeGb = safe) else cfg
        }
        saveConfigs(updated)
    }

    fun updateInstanceDesktopProfile(id: Int, desktopProfile: String) {
        val safe = DesktopProfiles.normalizeId(desktopProfile)
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(desktopProfile = safe) else cfg
        }
        saveConfigs(updated)
    }

    @Synchronized
    fun updateInstanceMirror(
        id: Int,
        packageMirrorId: String,
        customMirrorUrl: String,
        appliedMirrorKey: String = "",
    ) {
        val cleanId = packageMirrorId.trim().lowercase()
        val (safeId, safeCustom) = when {
            cleanId.isEmpty() -> "" to ""
            cleanId == DistroMirrorCatalog.ID_CUSTOM -> {
                val valid = DistroMirrorCatalog.normalizeAndValidateCustomUrl(customMirrorUrl).getOrNull()
                if (valid != null) DistroMirrorCatalog.ID_CUSTOM to valid else "" to ""
            }
            else -> DistroMirrorCatalog.normalizePresetId(cleanId) to ""
        }
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) {
                cfg.copy(
                    packageMirrorId = safeId,
                    customMirrorUrl = safeCustom,
                    appliedMirrorKey = appliedMirrorKey,
                )
            } else {
                cfg
            }
        }
        saveConfigs(updated)
    }

    @Synchronized
    fun updateInstanceAppliedMirrorKey(id: Int, appliedMirrorKey: String) {
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(appliedMirrorKey = appliedMirrorKey) else cfg
        }
        saveConfigs(updated)
    }

    @Synchronized
    fun updateInstanceSsh(id: Int, ssh: InstanceSshConfig): InstanceConfig? {
        val safePort = if (ssh.port in SshKeyTools.MIN_PORT..SshKeyTools.MAX_PORT) ssh.port else 0
        val sanitized = InstanceSshConfig(
            enabled = ssh.enabled,
            port = safePort,
            bindLan = ssh.bindLan,
            authorizedKeys = SshKeyTools.sanitizeAuthorizedKeys(ssh.authorizedKeys),
        )
        var target: InstanceConfig? = null
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(ssh = sanitized).also { target = it } else cfg
        }
        if (target != null) saveConfigs(updated)
        return target
    }

    @Synchronized
    fun updateInstanceClipboardSync(id: Int, enabled: Boolean): InstanceConfig? {
        var target: InstanceConfig? = null
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(clipboardSync = enabled).also { target = it } else cfg
        }
        if (target != null) saveConfigs(updated)
        return target
    }

    @Synchronized
    fun updateInstanceGuestLocale(id: Int, guestLocale: String): InstanceConfig? {
        val safe = DistroLocaleScripts.normalizeLocale(guestLocale)
        var target: InstanceConfig? = null
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(guestLocale = safe).also { target = it } else cfg
        }
        if (target != null) saveConfigs(updated)
        return target
    }

    @Synchronized
    fun updateInstanceNetworkMode(id: Int, networkMode: String): InstanceConfig? {
        val safe = normalizeNetworkMode(networkMode)
        var target: InstanceConfig? = null
        val updated = listConfigs().map { cfg ->
            if (cfg.id == id) cfg.copy(networkMode = safe).also { target = it } else cfg
        }
        if (target != null) saveConfigs(updated)
        return target
    }

    /* ==================== External GPU Driver Profiles ==================== */

    fun listDriverProfiles(): List<String> =
        paths.driversRoot.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != OFFICIAL_TURNIP_PROFILE_ID }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    fun officialTurnipStatus(): OfficialTurnipStatus =
        TurnipRuntimeDownloader.readInstalledStatus(paths.driversRoot)

    fun isOfficialTurnipInstalled(): Boolean = officialTurnipStatus().installed

    @Synchronized
    fun removeOfficialTurnip(): Boolean = synchronized(TurnipRuntimeDownloader.commitLock) {
        val dir = File(paths.driversRoot, OFFICIAL_TURNIP_PROFILE_ID)
        if (!dir.exists()) return false
        val trash = File(paths.driversRoot, "${TurnipRuntimeDownloader.TEMP_PREFIX}rm-${System.currentTimeMillis()}")
        if (dir.renameTo(trash)) {
            trash.deleteRecursively()
            true
        } else {
            dir.deleteRecursively()
        }
    }

    fun resolveEffectiveDriverDir(cfg: InstanceConfig): File? {
        if (cfg.driverProfile.isNotBlank()) {
            return driverProfileDir(cfg.driverProfile)
        }
        if (cfg.gpuMode in AUTO_TURNIP_GPU_MODES && isOfficialTurnipInstalled()) {
            return File(paths.driversRoot, OFFICIAL_TURNIP_PROFILE_ID)
        }
        return null
    }

    /** Canonical containment check prevents path traversal via malicious profile names (`../`). */
    fun driverProfileDir(profile: String): File? {
        if (profile.isBlank() || profile.contains('/') || profile.contains('\\') ||
            profile == "." || profile == ".." || profile.startsWith(".")
        ) {
            return null
        }
        val rootCanon = runCatching { paths.driversRoot.canonicalFile }.getOrNull() ?: return null
        val cand = runCatching { File(rootCanon, profile).canonicalFile }.getOrNull() ?: return null
        if (cand.parentFile != rootCanon || !cand.isDirectory) return null
        return cand
    }

    /**
     * Import a Linux glibc/musl Turnip/Vulkan external driver (.so, Khronos ICD .json, or .zip) via SAF
     * strictly inside private `vault/drivers/<profile>/` (mounted read-only at `/run/aegis/drivers/`).
     * Enforces zip-slip rejection, entry count (`<= 32`), and uncompressed byte cap (`<= 64 MiB`).
     */
    fun importDriverProfile(fileName: String, input: InputStream): String {
        val rawBase = fileName.substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (rawBase.startsWith(".") || rawBase.equals(OFFICIAL_TURNIP_PROFILE_ID, ignoreCase = true)) {
            throw SecurityException("Reserved driver profile name: $rawBase")
        }
        val base = rawBase.trim('.')
            .ifBlank { "driver_${System.currentTimeMillis()}" }
        if (base.startsWith(".") || base.equals(OFFICIAL_TURNIP_PROFILE_ID, ignoreCase = true)) {
            throw SecurityException("Reserved driver profile name: $base")
        }
        val rootCanon = paths.driversRoot.canonicalFile
        val targetDir = File(rootCanon, base).canonicalFile
        if (targetDir.parentFile != rootCanon) {
            throw SecurityException("Invalid driver profile name: $base")
        }
        targetDir.deleteRecursively()
        targetDir.mkdirs()

        try {
            val extractedSos = LinkedHashSet<File>()
            if (fileName.endsWith(".zip", ignoreCase = true) ||
                fileName.endsWith(".adpkg", ignoreCase = true)
            ) {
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
                        val rawName = entry.name
                        val normalized = rawName.replace('\\', '/')
                        if (normalized.startsWith("/") || normalized.split('/').any { it == ".." }) {
                            throw SecurityException("Zip slip detected in entry: $rawName")
                        }
                        if (!entry.isDirectory) {
                            val leaf = File(normalized).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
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
                                            throw IllegalArgumentException(
                                                "Driver zip exceeds 64 MiB uncompressed limit"
                                            )
                                        }
                                        out.write(buf, 0, r)
                                    }
                                }
                                outFile.setReadable(true, false)
                                if (leaf.endsWith(".so")) {
                                    outFile.setExecutable(true, false)
                                    extractedSos.add(outFile)
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } else {
                val safeLeaf = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    .ifBlank { "libvulkan_turnip.so" }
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
                if (safeLeaf.endsWith(".so")) {
                    outFile.setExecutable(true, false)
                    extractedSos.add(outFile)
                }
            }

            if (extractedSos.isEmpty()) {
                throw DriverImportException(DriverImportErrorReason.EMPTY_ARCHIVE, fileName)
            }
            for (soFile in extractedSos) {
                when (ElfDriverInspector.inspectFile(soFile)) {
                    is ElfDriverClassification.LinuxGlibc,
                    is ElfDriverClassification.LinuxMusl -> Unit
                    is ElfDriverClassification.AndroidBionic ->
                        throw DriverImportException(DriverImportErrorReason.BIONIC_INCOMPATIBLE, soFile.name)
                    is ElfDriverClassification.WrongArch ->
                        throw DriverImportException(DriverImportErrorReason.WRONG_ARCH, soFile.name)
                    is ElfDriverClassification.InvalidElf ->
                        throw DriverImportException(DriverImportErrorReason.INVALID_ELF, soFile.name)
                }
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
        if (profile == OFFICIAL_TURNIP_PROFILE_ID || profile.startsWith(".")) return
        driverProfileDir(profile)?.deleteRecursively()
        val updated = listConfigs().map { cfg ->
            if (cfg.driverProfile == profile) cfg.copy(driverProfile = "") else cfg
        }
        saveConfigs(updated)
    }

    /* ==================== Sparse Image Allocation, Restore Slots & Checkpoints ==================== */

    /**
     * Create a new instance entry and sparsely pre-size `rootfs.img` from the unprivileged App process!
     */
    @Synchronized
    fun allocateSparseInstance(
        name: String,
        distro: String,
        sizeGb: Int,
        desktopProfile: String = DesktopProfiles.DEFAULT_ID,
        distroId: String = "",
        packageMirrorId: String = "",
        customMirrorUrl: String = "",
        sshEnabled: Boolean = false,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ): InstanceConfig {
        val existing = listConfigs()
        val nextId = (existing.maxOfOrNull { it.id } ?: 0) + 1
        val instDir = File(paths.instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")

        val safeGb = sizeGb.coerceIn(DiskStorageStats.LINUX_MIN_GB, DiskStorageStats.LINUX_MAX_GB)
        // Create sparse file natively owned by App UID with app_data_file MCS label
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(safeGb.toLong() * 1024L * 1024L * 1024L)
        }

        val resolvedDistroId = DistroMirrorCatalog.resolveDistroId(distroId, distro).orEmpty()
        val cleanMirror = packageMirrorId.trim().lowercase()
        val (safeMirrorId, safeCustomUrl) = when {
            resolvedDistroId.isEmpty() || cleanMirror.isEmpty() -> "" to ""
            cleanMirror == DistroMirrorCatalog.ID_CUSTOM -> {
                val valid = DistroMirrorCatalog.normalizeAndValidateCustomUrl(customMirrorUrl).getOrNull()
                if (valid != null) DistroMirrorCatalog.ID_CUSTOM to valid else "" to ""
            }
            else -> DistroMirrorCatalog.normalizePresetId(cleanMirror) to ""
        }

        val cfg = InstanceConfig(
            id = nextId,
            name = name.ifBlank { "linux-$nextId" },
            distro = distro,
            sizeGb = safeGb,
            imagePath = imgFile.absolutePath,
            deltaImagePath = paths.deltaImageFile(nextId).absolutePath,
            hasCheckpoint = false,
            hostSocketDir = paths.instanceSocketDir(nextId).absolutePath,
            desktopProfile = DesktopProfiles.normalizeId(desktopProfile),
            distroId = resolvedDistroId,
            packageMirrorId = safeMirrorId,
            customMirrorUrl = safeCustomUrl,
            appliedMirrorKey = "",
            ssh = InstanceSshConfig(enabled = sshEnabled),
            guestLocale = DistroLocaleScripts.normalizeLocale(guestLocale),
        )
        saveConfigs(existing + cfg)
        return cfg
    }

    @Synchronized
    fun prepareRestoreSlot(): Pair<Int, File> {
        val existing = listConfigs()
        var nextId = (existing.maxOfOrNull { it.id } ?: 0) + 1
        while (File(paths.instancesRoot, "inst_$nextId").exists()) {
            nextId++
        }
        val instDir = File(paths.instancesRoot, "inst_$nextId").apply { mkdirs() }
        val imgFile = File(instDir, "rootfs.img")
        RandomAccessFile(imgFile, "rw").use { raf ->
            raf.setLength(4096L)
        }
        return nextId to imgFile
    }

    @Synchronized
    fun commitRestoredSlot(id: Int, manifest: BackupManifestDto): InstanceConfig {
        val existing = listConfigs()
        val imgFile = paths.instanceImageFile(id)
        val logicalBytes = manifest.rootfsLogicalBytes.takeIf { it > 0L }
            ?: (4L * 1024L * 1024L * 1024L)
        val logicalGb = ((logicalBytes + (1024L * 1024L * 1024L - 1)) / (1024L * 1024L * 1024L))
            .toInt()
            .coerceAtLeast(1)
        fun sanitizeLabel(raw: String, fallback: String): String =
            raw.filter { it >= ' ' && it != '\u007F' }.trim().take(64).ifBlank { fallback }
        val rawName = sanitizeLabel(manifest.name, "restored-$id")
        val rawDistro = sanitizeLabel(manifest.distro, "Restored Linux")
        val uniqueName = if (existing.any { it.name == rawName }) "${rawName}-restored-$id" else rawName
        val safeGpu = manifest.gpuMode.takeIf { it in ALLOWED_GPU_MODES } ?: "auto"
        val safeSudo = manifest.sudoPolicy.takeIf { it in ALLOWED_SUDO_POLICIES } ?: "passwordless"
        val resolvedSizeGb = (if (manifest.sizeGb > 0) manifest.sizeGb else logicalGb)
            .coerceIn(1, DiskStorageStats.LINUX_MAX_GB)
        val cfg = InstanceConfig(
            id = id,
            name = uniqueName,
            distro = rawDistro,
            sizeGb = resolvedSizeGb,
            imagePath = imgFile.absolutePath,
            deltaImagePath = paths.deltaImageFile(id).absolutePath,
            hasCheckpoint = false,
            hostSocketDir = paths.instanceSocketDir(id).absolutePath,
            gpuMode = safeGpu,
            sudoPolicy = safeSudo,
            distroId = DistroMirrorCatalog.resolveDistroId("", rawDistro).orEmpty(),
            appliedMirrorKey = "",
            ssh = InstanceSshConfig(),
            clipboardSync = false,
        )
        saveConfigs(existing + cfg)
        return cfg
    }

    fun discardRestoreSlot(id: Int) {
        File(paths.instancesRoot, "inst_$id").deleteRecursively()
        File(paths.runRoot, "ct_$id").deleteRecursively()
    }

    /** Allocate App-owned sparse OverlayFS delta.img (native App UID + app_data_file MCS label). */
    fun allocateCheckpointDelta(id: Int, sizeGb: Int = 2): File {
        val instDir = File(paths.instancesRoot, "inst_$id").apply { mkdirs() }
        val delta = File(instDir, "delta.img")
        RandomAccessFile(delta, "rw").use { raf ->
            raf.setLength(sizeGb.toLong() * 1024L * 1024L * 1024L)
        }
        return delta
    }

    fun deleteCheckpointDelta(id: Int): Boolean {
        val f = paths.deltaImageFile(id)
        return !f.exists() || f.delete()
    }

    fun deleteInstanceFiles(id: Int) {
        val updated = listConfigs().filterNot { it.id == id }
        saveConfigs(updated)
        File(paths.instancesRoot, "inst_$id").deleteRecursively()
        File(paths.runRoot, "ct_$id").deleteRecursively()
    }
}
