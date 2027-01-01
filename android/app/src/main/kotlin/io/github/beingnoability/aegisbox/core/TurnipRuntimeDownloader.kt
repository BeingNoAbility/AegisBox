package io.github.beingnoability.aegisbox.core

import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

@Serializable
data class TurnipVariantManifest(
    val path: String,
    val sha256: String,
    @SerialName("size_bytes") val sizeBytes: Long,
)

@Serializable
data class TurnipManifest(
    @SerialName("schema_version") val schemaVersion: Int,
    val version: String,
    @SerialName("mesa_version") val mesaVersion: String,
    val arch: String,
    @SerialName("asset_filename") val assetFilename: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    val glibc: TurnipVariantManifest,
    val musl: TurnipVariantManifest,
)

data class OfficialTurnipStatus(
    val installed: Boolean,
    val version: String = "",
    val mesaVersion: String = "",
    val installedAtEpochMs: Long = 0L,
    val totalBytes: Long = 0L,
)

enum class TurnipStage { FETCHING_MANIFEST, DOWNLOADING, VERIFYING, INSTALLING }

data class TurnipDownloadProgress(
    val stage: TurnipStage,
    val bytesRead: Long = 0L,
    val totalBytes: Long = -1L,
)

@Serializable
private data class RawTurnipVariantDto(
    val path: String? = null,
    val sha256: String? = null,
    @SerialName("size_bytes") val sizeBytes: Long? = null,
)

@Serializable
private data class RawTurnipVariantsDto(
    val glibc: RawTurnipVariantDto? = null,
    val musl: RawTurnipVariantDto? = null,
)

@Serializable
private data class RawTurnipManifestDto(
    @SerialName("schema_version") val schemaVersion: Int? = null,
    val version: String? = null,
    @SerialName("mesa_version") val mesaVersion: String? = null,
    val arch: String? = null,
    @SerialName("asset_filename") val assetFilename: String? = null,
    @SerialName("size_bytes") val sizeBytes: Long? = null,
    val sha256: String? = null,
    val variants: RawTurnipVariantsDto? = null,
)

@Serializable
private data class InstalledTurnipMetadata(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val version: String = "",
    @SerialName("mesa_version") val mesaVersion: String = "",
    val arch: String = "aarch64",
    @SerialName("asset_filename") val assetFilename: String = "",
    @SerialName("archive_sha256") val archiveSha256: String = "",
    @SerialName("glibc_sha256") val glibcSha256: String = "",
    @SerialName("musl_sha256") val muslSha256: String = "",
    @SerialName("installed_at_epoch_ms") val installedAtEpochMs: Long = 0L,
    @SerialName("total_bytes") val totalBytes: Long = 0L,
)

/**
 * Hardened on-demand downloader & atomic installer for the official AegisBox dual-libc
 * (glibc + musl) Mesa Turnip KGSL Vulkan runtime bundle.
 *
 * Security invariants:
 * - Zero telemetry: sends only `User-Agent: AegisBox` ([AppUpdateChecker.MINIMAL_USER_AGENT]).
 * - Strict host allowlist ([ALLOWED_HOSTS]) enforced on every hop and redirect via [SafeHttpsClient].
 * - Never trusts manifest download URLs: constructs `${RELEASE_BASE_URL}${manifest.assetFilename}`
 *   only after validating `asset_filename` against a strict regex.
 * - Verifies exact byte length and constant-time SHA-256 of the archive BEFORE opening [ZipInputStream].
 * - Enforces zip-slip protection, entry cap, uncompressed byte cap, dual-variant SHA-256, and
 *   [ElfDriverInspector] ABI verification (`LinuxGlibc` + `LinuxMusl`, `EM_AARCH64`).
 * - Commits via directory rename (`SIGBUS`-safe when existing containers have the previous `.so` mapped).
 */
class TurnipRuntimeDownloader(
    private val driversRoot: File,
    private val expectedArch: () -> String = { VaultPaths.deviceArch() },
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val resolver: (String) -> Array<InetAddress>? = { h ->
        runCatching { InetAddress.getAllByName(h) }.getOrNull()
    },
    private val localIpsOverride: Set<IpBytesKey>? = null,
    private val connectionFactory: (URL) -> HttpURLConnection = { u ->
        u.openConnection() as HttpURLConnection
    },
    private val renameDir: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
) {
    companion object {
        const val OFFICIAL_TURNIP_PROFILE_ID = "aegis-turnip-official"
        const val RELEASE_BASE_URL =
            "https://github.com/BeingNoAbility/AegisBox/releases/download/turnip-runtime/"
        const val MANIFEST_URL = "${RELEASE_BASE_URL}turnip-manifest.json"
        val ALLOWED_HOSTS: Set<String> = setOf(
            "github.com",
            "release-assets.githubusercontent.com",
            "objects.githubusercontent.com",
        )
        const val MAX_MANIFEST_BYTES = 64 * 1024
        const val MAX_ARCHIVE_BYTES = 32L * 1024L * 1024L
        const val MAX_EXTRACTED_BYTES = 64L * 1024L * 1024L
        const val MAX_ZIP_ENTRIES = 16

        const val GLIBC_VARIANT_PATH = "glibc/libvulkan_freedreno.so"
        const val MUSL_VARIANT_PATH = "musl/libvulkan_freedreno.so"
        const val INSTALLED_META_FILENAME = "installed.json"
        internal const val TEMP_PREFIX = ".turnip-"

        private const val REQUIRED_ARCH = "aarch64"
        private const val MIN_ARCHIVE_BYTES = 1024L
        private const val MIN_VARIANT_BYTES = 64L
        private const val PROGRESS_EMIT_STEP_BYTES = 64 * 1024L

        private val VERSION_REGEX = Regex("^[0-9A-Za-z._-]{1,48}$")
        private val ASSET_FILENAME_REGEX = Regex("^aegis-turnip-kgsl-[0-9A-Za-z._-]{1,64}\\.zip$")
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val tempSeq = AtomicLong(0L)
        private val activeTempPaths = ConcurrentHashMap.newKeySet<String>()
        internal val commitLock = Any()

        fun parseAndValidateManifest(
            rawJson: String,
            expectedArch: String = REQUIRED_ARCH,
        ): TurnipManifest {
            if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_MANIFEST_BYTES) {
                throw IllegalArgumentException("Turnip manifest exceeds $MAX_MANIFEST_BYTES bytes")
            }
            val raw = try {
                DaemonJson.decodeFromString<RawTurnipManifestDto>(rawJson)
            } catch (e: Exception) {
                throw IllegalArgumentException("Malformed Turnip manifest JSON: ${e.message}", e)
            }

            val schemaVersion = raw.schemaVersion
                ?: throw IllegalArgumentException("Missing schema_version")
            val version = raw.version?.trim().orEmpty()
            val mesaVersion = raw.mesaVersion?.trim().orEmpty()
            val arch = raw.arch?.trim().orEmpty()
            val assetFilename = raw.assetFilename?.trim().orEmpty()
            val sizeBytes = raw.sizeBytes ?: -1L
            val sha256 = raw.sha256?.trim()?.lowercase(Locale.US).orEmpty()

            val rawGlibc = raw.variants?.glibc
                ?: throw IllegalArgumentException("Missing variants.glibc")
            val rawMusl = raw.variants.musl
                ?: throw IllegalArgumentException("Missing variants.musl")

            val manifest = TurnipManifest(
                schemaVersion = schemaVersion,
                version = version,
                mesaVersion = mesaVersion,
                arch = arch,
                assetFilename = assetFilename,
                sizeBytes = sizeBytes,
                sha256 = sha256,
                glibc = TurnipVariantManifest(
                    path = rawGlibc.path?.trim().orEmpty(),
                    sha256 = rawGlibc.sha256?.trim()?.lowercase(Locale.US).orEmpty(),
                    sizeBytes = rawGlibc.sizeBytes ?: -1L,
                ),
                musl = TurnipVariantManifest(
                    path = rawMusl.path?.trim().orEmpty(),
                    sha256 = rawMusl.sha256?.trim()?.lowercase(Locale.US).orEmpty(),
                    sizeBytes = rawMusl.sizeBytes ?: -1L,
                ),
            )
            return validateManifest(manifest, expectedArch)
        }

        internal fun validateManifest(
            manifest: TurnipManifest,
            expectedArch: String = REQUIRED_ARCH,
        ): TurnipManifest {
            if (manifest.schemaVersion != 1) {
                throw IllegalArgumentException("Unsupported Turnip manifest schema_version: ${manifest.schemaVersion}")
            }
            if (expectedArch != REQUIRED_ARCH) {
                throw IllegalArgumentException("Official Turnip runtime requires $REQUIRED_ARCH (host arch: $expectedArch)")
            }
            if (manifest.arch != expectedArch) {
                throw IllegalArgumentException("Manifest arch '${manifest.arch}' does not match required '$expectedArch'")
            }
            if (!VERSION_REGEX.matches(manifest.version)) {
                throw IllegalArgumentException("Invalid Turnip manifest version: '${manifest.version}'")
            }
            if (!VERSION_REGEX.matches(manifest.mesaVersion)) {
                throw IllegalArgumentException("Invalid Turnip manifest mesa_version: '${manifest.mesaVersion}'")
            }
            if (!ASSET_FILENAME_REGEX.matches(manifest.assetFilename) || manifest.assetFilename.contains("..")) {
                throw IllegalArgumentException("Invalid Turnip asset_filename: '${manifest.assetFilename}'")
            }
            if (manifest.sizeBytes !in MIN_ARCHIVE_BYTES..MAX_ARCHIVE_BYTES) {
                throw IllegalArgumentException("Invalid Turnip archive size_bytes: ${manifest.sizeBytes}")
            }
            if (!SHA256_REGEX.matches(manifest.sha256)) {
                throw IllegalArgumentException("Invalid Turnip archive sha256")
            }
            validateVariant(manifest.glibc, GLIBC_VARIANT_PATH, "glibc")
            validateVariant(manifest.musl, MUSL_VARIANT_PATH, "musl")
            if (manifest.glibc.sizeBytes + manifest.musl.sizeBytes > MAX_EXTRACTED_BYTES) {
                throw IllegalArgumentException("Combined Turnip variant sizes exceed $MAX_EXTRACTED_BYTES bytes")
            }
            return manifest.copy(
                sha256 = manifest.sha256.lowercase(Locale.US),
                glibc = manifest.glibc.copy(sha256 = manifest.glibc.sha256.lowercase(Locale.US)),
                musl = manifest.musl.copy(sha256 = manifest.musl.sha256.lowercase(Locale.US)),
            )
        }

        private fun validateVariant(
            variant: TurnipVariantManifest,
            expectedPath: String,
            label: String,
        ) {
            if (variant.path != expectedPath) {
                throw IllegalArgumentException("Invalid $label variant path: '${variant.path}'")
            }
            if (!SHA256_REGEX.matches(variant.sha256)) {
                throw IllegalArgumentException("Invalid $label variant sha256")
            }
            if (variant.sizeBytes !in MIN_VARIANT_BYTES..MAX_EXTRACTED_BYTES) {
                throw IllegalArgumentException("Invalid $label variant size_bytes: ${variant.sizeBytes}")
            }
        }

        fun readInstalledStatus(driversRoot: File): OfficialTurnipStatus {
            val dir = File(driversRoot, OFFICIAL_TURNIP_PROFILE_ID)
            if (!dir.isDirectory) return OfficialTurnipStatus(installed = false)
            val glibcFile = File(dir, GLIBC_VARIANT_PATH)
            val muslFile = File(dir, MUSL_VARIANT_PATH)
            if (!glibcFile.isFile || glibcFile.length() <= 0L || !muslFile.isFile || muslFile.length() <= 0L) {
                return OfficialTurnipStatus(installed = false)
            }
            val metaFile = File(dir, INSTALLED_META_FILENAME)
            val meta = if (metaFile.isFile) {
                runCatching {
                    DaemonJson.decodeFromString<InstalledTurnipMetadata>(metaFile.readText(Charsets.UTF_8))
                }.getOrNull()
            } else {
                null
            }
            val totalBytes = meta?.totalBytes?.takeIf { it > 0L } ?: (glibcFile.length() + muslFile.length())
            return OfficialTurnipStatus(
                installed = true,
                version = meta?.version.orEmpty(),
                mesaVersion = meta?.mesaVersion.orEmpty(),
                installedAtEpochMs = meta?.installedAtEpochMs ?: 0L,
                totalBytes = totalBytes,
            )
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun sha256Bytes(file: File): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            file.inputStream().use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest()
        }

        private inline fun ignoreErrors(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
                // Best-effort cleanup / non-fatal OS hook
            }
        }

        private fun applyPosixMode(file: File, mode: Int, executable: Boolean) {
            file.setReadable(true, false)
            file.setWritable(true, true)
            file.setExecutable(executable, false)
            ignoreErrors { Os.chmod(file.absolutePath, mode) }
        }
    }

    fun fetchManifest(
        onActiveConnection: ((HttpURLConnection?) -> Unit)? = null,
    ): TurnipManifest {
        val arch = expectedArch()
        if (arch != REQUIRED_ARCH) {
            throw IllegalArgumentException("Official Turnip runtime requires $REQUIRED_ARCH (host arch: $arch)")
        }
        val resp = SafeHttpsClient.openVerifiedConnection(
            urlStr = MANIFEST_URL,
            method = "GET",
            connectTimeoutMs = 15_000,
            readTimeoutMs = 20_000,
            rejectHtmlContentType = true,
            userAgent = AppUpdateChecker.MINIMAL_USER_AGENT,
            resolver = resolver,
            localIpsOverride = localIpsOverride,
            connectionFactory = connectionFactory,
            onActiveConnection = onActiveConnection,
            allowedHosts = ALLOWED_HOSTS,
        )
        return try {
            if (resp.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Unexpected HTTP ${resp.responseCode} fetching Turnip manifest")
            }
            val rawJson = SafeHttpsClient.readTextBounded(resp.connection, maxBytes = MAX_MANIFEST_BYTES)
            parseAndValidateManifest(rawJson, expectedArch = arch)
        } finally {
            ignoreErrors { resp.connection.disconnect() }
            onActiveConnection?.invoke(null)
        }
    }

    fun downloadAndInstall(
        manifest: TurnipManifest? = null,
        onProgress: (TurnipDownloadProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        onActiveConnection: ((HttpURLConnection?) -> Unit)? = null,
    ): OfficialTurnipStatus {
        checkCancelled(isCancelled)
        driversRoot.mkdirs()
        sweepStaleTemps()
        checkCancelled(isCancelled)

        val arch = expectedArch()
        if (arch != REQUIRED_ARCH) {
            throw IllegalArgumentException("Official Turnip runtime requires $REQUIRED_ARCH (host arch: $arch)")
        }

        val resolvedManifest = if (manifest != null) {
            validateManifest(manifest, expectedArch = arch)
        } else {
            onProgress(TurnipDownloadProgress(TurnipStage.FETCHING_MANIFEST))
            fetchManifest(onActiveConnection = onActiveConnection)
        }
        checkCancelled(isCancelled)

        val ts = "${nowEpochMs()}-${tempSeq.incrementAndGet()}"
        val downloadTmp = File(driversRoot, "${TEMP_PREFIX}download-$ts.zip.tmp")
        val stagingDir = File(driversRoot, "${TEMP_PREFIX}staging-$ts")
        val backupDir = File(driversRoot, "${TEMP_PREFIX}old-$ts")
        val targetDir = File(driversRoot, OFFICIAL_TURNIP_PROFILE_ID)
        val registeredTemps = listOf(downloadTmp, stagingDir, backupDir).map { it.absolutePath }
        activeTempPaths.addAll(registeredTemps)

        try {
            downloadAndVerifyArchive(
                manifest = resolvedManifest,
                downloadTmp = downloadTmp,
                onProgress = onProgress,
                isCancelled = isCancelled,
                onActiveConnection = onActiveConnection,
            )
            checkCancelled(isCancelled)

            extractAndVerifyVariants(
                manifest = resolvedManifest,
                downloadTmp = downloadTmp,
                stagingDir = stagingDir,
                isCancelled = isCancelled,
            )
            checkCancelled(isCancelled)

            onProgress(
                TurnipDownloadProgress(
                    stage = TurnipStage.INSTALLING,
                    bytesRead = resolvedManifest.sizeBytes,
                    totalBytes = resolvedManifest.sizeBytes,
                ),
            )
            val glibcFile = File(stagingDir, GLIBC_VARIANT_PATH)
            val muslFile = File(stagingDir, MUSL_VARIANT_PATH)
            val installedAt = nowEpochMs()
            val totalBytes = glibcFile.length() + muslFile.length()

            applyPosixMode(stagingDir, 0x1ED, executable = true) // 0755
            applyPosixMode(File(stagingDir, "glibc"), 0x1ED, executable = true)
            applyPosixMode(File(stagingDir, "musl"), 0x1ED, executable = true)
            applyPosixMode(glibcFile, 0x1ED, executable = true)
            applyPosixMode(muslFile, 0x1ED, executable = true)

            val meta = InstalledTurnipMetadata(
                schemaVersion = 1,
                version = resolvedManifest.version,
                mesaVersion = resolvedManifest.mesaVersion,
                arch = resolvedManifest.arch,
                assetFilename = resolvedManifest.assetFilename,
                archiveSha256 = resolvedManifest.sha256,
                glibcSha256 = resolvedManifest.glibc.sha256,
                muslSha256 = resolvedManifest.musl.sha256,
                installedAtEpochMs = installedAt,
                totalBytes = totalBytes,
            )
            val metaFile = File(stagingDir, INSTALLED_META_FILENAME)
            FileOutputStream(metaFile).use { fos ->
                fos.write(AegisJson.encodeToString(meta).toByteArray(Charsets.UTF_8))
                fos.flush()
                ignoreErrors { fos.fd.sync() }
            }
            applyPosixMode(metaFile, 0x1A4, executable = false) // 0644

            synchronized(commitLock) {
                checkCancelled(isCancelled)
                commitStagingAtomically(
                    stagingDir = stagingDir,
                    targetDir = targetDir,
                    backupDir = backupDir,
                )
            }

            return OfficialTurnipStatus(
                installed = true,
                version = resolvedManifest.version,
                mesaVersion = resolvedManifest.mesaVersion,
                installedAtEpochMs = installedAt,
                totalBytes = totalBytes,
            )
        } finally {
            ignoreErrors { downloadTmp.delete() }
            if (stagingDir.exists()) ignoreErrors { stagingDir.deleteRecursively() }
            if (backupDir.exists() && targetDir.exists()) ignoreErrors { backupDir.deleteRecursively() }
            activeTempPaths.removeAll(registeredTemps.toSet())
        }
    }

    private fun sweepStaleTemps() {
        val children = driversRoot.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(TEMP_PREFIX) && child.absolutePath !in activeTempPaths) {
                ignoreErrors { child.deleteRecursively() }
            }
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Turnip download cancelled")
        }
    }

    private fun downloadAndVerifyArchive(
        manifest: TurnipManifest,
        downloadTmp: File,
        onProgress: (TurnipDownloadProgress) -> Unit,
        isCancelled: () -> Boolean,
        onActiveConnection: ((HttpURLConnection?) -> Unit)?,
    ) {
        val archiveUrl = "$RELEASE_BASE_URL${manifest.assetFilename}"
        val resp = SafeHttpsClient.openVerifiedConnection(
            urlStr = archiveUrl,
            method = "GET",
            connectTimeoutMs = 15_000,
            readTimeoutMs = 30_000,
            rejectHtmlContentType = true,
            userAgent = AppUpdateChecker.MINIMAL_USER_AGENT,
            resolver = resolver,
            localIpsOverride = localIpsOverride,
            connectionFactory = connectionFactory,
            onActiveConnection = onActiveConnection,
            allowedHosts = ALLOWED_HOSTS,
        )
        try {
            if (resp.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Unexpected HTTP ${resp.responseCode} downloading Turnip archive")
            }
            if (resp.contentLength > 0L && resp.contentLength > MAX_ARCHIVE_BYTES) {
                throw IOException("Turnip archive exceeds $MAX_ARCHIVE_BYTES byte ceiling")
            }
            if (resp.contentLength > 0L && resp.contentLength != manifest.sizeBytes) {
                throw IOException(
                    "Turnip archive Content-Length ${resp.contentLength} != manifest size ${manifest.sizeBytes}",
                )
            }

            onProgress(TurnipDownloadProgress(TurnipStage.DOWNLOADING, 0L, manifest.sizeBytes))
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16384)
            var bytesRead = 0L
            var lastEmitted = 0L

            resp.connection.inputStream.use { inp ->
                FileOutputStream(downloadTmp).use { fos ->
                    while (true) {
                        checkCancelled(isCancelled)
                        val n = inp.read(buf)
                        if (n <= 0) break
                        bytesRead += n
                        if (bytesRead > MAX_ARCHIVE_BYTES || bytesRead > manifest.sizeBytes) {
                            throw IOException("Turnip archive stream exceeded expected size ${manifest.sizeBytes}")
                        }
                        md.update(buf, 0, n)
                        fos.write(buf, 0, n)
                        if (bytesRead - lastEmitted >= PROGRESS_EMIT_STEP_BYTES || bytesRead == manifest.sizeBytes) {
                            lastEmitted = bytesRead
                            onProgress(TurnipDownloadProgress(TurnipStage.DOWNLOADING, bytesRead, manifest.sizeBytes))
                        }
                    }
                    fos.flush()
                    ignoreErrors { fos.fd.sync() }
                }
            }

            checkCancelled(isCancelled)
            onProgress(TurnipDownloadProgress(TurnipStage.VERIFYING, bytesRead, manifest.sizeBytes))

            if (bytesRead != manifest.sizeBytes) {
                throw IOException("Truncated Turnip archive: expected ${manifest.sizeBytes} bytes, got $bytesRead")
            }
            val actualDigest = md.digest()
            val expectedDigest = hexToBytes(manifest.sha256)
            if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
                throw SecurityException("Turnip archive SHA-256 verification failed")
            }
        } finally {
            ignoreErrors { resp.connection.disconnect() }
            onActiveConnection?.invoke(null)
        }
    }

    private fun extractAndVerifyVariants(
        manifest: TurnipManifest,
        downloadTmp: File,
        stagingDir: File,
        isCancelled: () -> Boolean,
    ) {
        if (!stagingDir.mkdirs()) {
            throw IOException("Failed to create Turnip staging directory")
        }
        val stagingCanon = stagingDir.canonicalFile
        val allowedPaths = setOf(GLIBC_VARIANT_PATH, MUSL_VARIANT_PATH)
        val extracted = HashSet<String>(2)
        var entryCount = 0
        var totalExtracted = 0L
        val buf = ByteArray(16384)

        ZipInputStream(BufferedInputStream(downloadTmp.inputStream())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                checkCancelled(isCancelled)
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw SecurityException("Turnip archive exceeds max $MAX_ZIP_ENTRIES entries")
                }
                val rawName = entry.name
                val normalized = rawName.replace('\\', '/')
                if (normalized.isEmpty() ||
                    normalized.startsWith("/") ||
                    normalized.contains('\u0000') ||
                    normalized.split('/').any { it == ".." }
                ) {
                    throw SecurityException("Zip slip detected in Turnip archive entry: $rawName")
                }

                if (!entry.isDirectory) {
                    if (normalized in allowedPaths) {
                        if (!extracted.add(normalized)) {
                            throw SecurityException("Duplicate Turnip archive entry: $normalized")
                        }
                        val outFile = File(stagingCanon, normalized).canonicalFile
                        val prefix = stagingCanon.path + File.separator
                        if (!outFile.path.startsWith(prefix)) {
                            throw SecurityException("Zip slip containment violation: $rawName")
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                checkCancelled(isCancelled)
                                val r = zis.read(buf)
                                if (r <= 0) break
                                totalExtracted += r
                                if (totalExtracted > MAX_EXTRACTED_BYTES) {
                                    throw SecurityException(
                                        "Turnip archive exceeds $MAX_EXTRACTED_BYTES byte uncompressed cap",
                                    )
                                }
                                fos.write(buf, 0, r)
                            }
                            fos.flush()
                        }
                    } else if (normalized.endsWith(".so", ignoreCase = true) ||
                        normalized.contains(".so.", ignoreCase = true)
                    ) {
                        throw SecurityException("Unexpected shared library in Turnip archive: $normalized")
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        verifyExtractedVariant(
            file = File(stagingDir, GLIBC_VARIANT_PATH),
            expected = manifest.glibc,
            expectedClass = ElfDriverClassification.LinuxGlibc,
            label = "glibc",
        )
        verifyExtractedVariant(
            file = File(stagingDir, MUSL_VARIANT_PATH),
            expected = manifest.musl,
            expectedClass = ElfDriverClassification.LinuxMusl,
            label = "musl",
        )
    }

    private fun verifyExtractedVariant(
        file: File,
        expected: TurnipVariantManifest,
        expectedClass: ElfDriverClassification,
        label: String,
    ) {
        if (!file.isFile) {
            throw SecurityException("Missing $label Turnip binary (${expected.path})")
        }
        if (file.length() != expected.sizeBytes) {
            throw SecurityException(
                "Turnip $label binary size mismatch: expected ${expected.sizeBytes}, got ${file.length()}",
            )
        }
        val actualHash = sha256Bytes(file)
        val expectedHash = hexToBytes(expected.sha256)
        if (!MessageDigest.isEqual(actualHash, expectedHash)) {
            throw SecurityException("Turnip $label binary SHA-256 verification failed")
        }
        val classification = ElfDriverInspector.inspectFile(file, ElfDriverInspector.EM_AARCH64)
        if (classification != expectedClass) {
            throw SecurityException(
                "Turnip $label binary failed ELF ABI verification: expected $expectedClass, got $classification",
            )
        }
    }

    private fun commitStagingAtomically(
        stagingDir: File,
        targetDir: File,
        backupDir: File,
    ) {
        val hadExisting = targetDir.exists()
        if (hadExisting && !renameDir(targetDir, backupDir)) {
            throw IOException("Failed to rotate existing official Turnip directory")
        }
        if (!renameDir(stagingDir, targetDir)) {
            if (hadExisting && backupDir.exists() && !renameDir(backupDir, targetDir)) {
                throw IOException("Failed to commit staged official Turnip directory and rollback failed")
            }
            throw IOException("Failed to atomically commit official Turnip directory")
        }
        if (backupDir.exists()) {
            ignoreErrors { backupDir.deleteRecursively() }
        }
    }
}
