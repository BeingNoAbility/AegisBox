package io.github.beingnoability.aegisbox.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors

internal data class SimpleStreamsRootfsItem(
    val version: String,
    val relPath: String,
    val sha256: String,
)

internal data class CrossVerifiedSimpleStreamsChoice(
    val version: String,
    val relPath: String,
    val sha256: String,
    val crossVerifiedOfficial: Boolean,
)

/**
 * Official multi-distro rootfs catalog, mirror-accelerated SHA-256 verified HTTPS downloads
 * (using [SafeHttpsClient] anti-SSRF redirect guards), LinuxContainers SimpleStreams version-
 * intersection cross-verification, and SAF tarball staging into `vault/cache/`.
 */
class DistroDownloader(private val paths: VaultPaths) {
    companion object {
        private val SHA256_HEX_RE = Regex("^[0-9a-fA-F]{64}$")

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

        internal fun parseSimpleStreamsVersions(
            body: String,
            productKey: String,
        ): Map<String, SimpleStreamsRootfsItem> {
            val root = Json.parseToJsonElement(body).jsonObject
            val products = root["products"]?.jsonObject
                ?: throw IllegalStateException("SimpleStreams index missing 'products'")
            val prod = products[productKey]?.jsonObject
                ?: throw IllegalStateException("Product '$productKey' not found in LinuxContainers index")
            val versions = prod["versions"]?.jsonObject
                ?: throw IllegalStateException("No versions map for $productKey")
            val result = LinkedHashMap<String, SimpleStreamsRootfsItem>()
            for ((ver, verEl) in versions) {
                val rootfsItem = verEl.jsonObject["items"]?.jsonObject?.get("root.tar.xz")?.jsonObject ?: continue
                val relPath = rootfsItem["path"]?.jsonPrimitive?.content.orEmpty()
                if (!relPath.startsWith("images/") || relPath.contains("..") || relPath.contains("://")) {
                    throw SecurityException("Suspicious SimpleStreams path rejected: $relPath")
                }
                val sha256 = rootfsItem["sha256"]?.jsonPrimitive?.content.orEmpty()
                if (!SHA256_HEX_RE.matches(sha256)) {
                    throw SecurityException("Invalid SHA-256 digest in SimpleStreams index")
                }
                result[ver] = SimpleStreamsRootfsItem(ver, relPath, sha256.lowercase())
            }
            if (result.isEmpty()) {
                throw IllegalStateException("No valid root.tar.xz builds available for $productKey")
            }
            return result
        }

        /**
         * Select the newest build available on [mirrorVersions] while anchoring trust to
         * [officialVersions] whenever reachable (prevents 1-day mirror sync lag 404s AND blocks
         * any tampered mirror index!).
         */
        internal fun selectCrossVerifiedVersion(
            mirrorVersions: Map<String, SimpleStreamsRootfsItem>,
            officialVersions: Map<String, SimpleStreamsRootfsItem>?,
        ): CrossVerifiedSimpleStreamsChoice? {
            if (officialVersions != null && officialVersions.isNotEmpty()) {
                val commonVer = (officialVersions.keys intersect mirrorVersions.keys).sorted().lastOrNull()
                    ?: return null
                val off = officialVersions.getValue(commonVer)
                val mir = mirrorVersions.getValue(commonVer)
                if (!mir.sha256.equals(off.sha256, ignoreCase = true) || mir.relPath != off.relPath) {
                    throw SecurityException(
                        "Mirror SimpleStreams SHA-256/path mismatch against official for $commonVer"
                    )
                }
                return CrossVerifiedSimpleStreamsChoice(
                    version = commonVer,
                    relPath = off.relPath,
                    sha256 = off.sha256,
                    crossVerifiedOfficial = true,
                )
            }
            val latestVer = mirrorVersions.keys.sorted().lastOrNull() ?: return null
            val item = mirrorVersions.getValue(latestVer)
            return CrossVerifiedSimpleStreamsChoice(
                version = latestVer,
                relPath = item.relPath,
                sha256 = item.sha256,
                crossVerifiedOfficial = false,
            )
        }
    }

    private fun checkCachedVerifiedFile(fileName: String, expectedSha256: String): File? {
        val outFile = File(paths.cacheRoot, fileName)
        if (outFile.exists() && outFile.length() > 1_000_000L) {
            if (VaultPaths.sha256Hex(outFile).equals(expectedSha256, ignoreCase = true)) {
                return outFile
            }
            outFile.delete()
        }
        return null
    }

    private fun downloadVerifiedFile(
        urlStr: String,
        fileName: String,
        expectedSha256: String,
        label: String,
        mirrorLabel: String,
        onProgress: (ProgressEvent) -> Unit,
    ): File {
        checkCachedVerifiedFile(fileName, expectedSha256)?.let { cached ->
            onProgress(ProgressEvent.UsingCachedDistro(label))
            return cached
        }

        if (paths.cacheRoot.usableSpace < 512L * 1024L * 1024L) {
            throw IllegalStateException("Insufficient free space on /data to cache $label (< 512 MiB)")
        }

        val tmpFile = File(paths.cacheRoot, "$fileName.part")
        onProgress(ProgressEvent.DownloadingDistro(label, null, 0.0, null, mirrorLabel))
        val resp = SafeHttpsClient.openVerifiedConnection(
            urlStr = urlStr,
            method = "GET",
            connectTimeoutMs = 20_000,
            readTimeoutMs = 60_000,
            allowPrivateInitialHost = false,
            allowHttpForExactHost = null,
            rejectHtmlContentType = true,
        )
        val conn = resp.connection
        try {
            if (resp.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${resp.responseCode} downloading $urlStr")
            }
            val contentLength = resp.contentLength
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var downloaded = 0L
            var lastReportMs = 0L
            conn.inputStream.use { inp ->
                tmpFile.outputStream().use { out ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedIOException("Download cancelled")
                        }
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
                                val pct = ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                                val totMb = contentLength / (1024.0 * 1024.0)
                                onProgress(ProgressEvent.DownloadingDistro(label, pct, mb, totMb, mirrorLabel))
                            } else {
                                onProgress(ProgressEvent.DownloadingDistro(label, null, mb, null, mirrorLabel))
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
            if (!tmpFile.renameTo(File(paths.cacheRoot, fileName))) {
                val outFile = File(paths.cacheRoot, fileName)
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            val outFile = File(paths.cacheRoot, fileName)
            onProgress(ProgressEvent.VerifyingDistro(label, outFile.length() / (1024 * 1024)))
            return outFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchSimpleStreamsIndex(
        baseUrl: String,
        productKey: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Map<String, SimpleStreamsRootfsItem> {
        val url = "${baseUrl.trimEnd('/')}/streams/v1/images.json"
        val resp = SafeHttpsClient.openVerifiedConnection(
            urlStr = url,
            method = "GET",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            allowPrivateInitialHost = false,
            allowHttpForExactHost = null,
            rejectHtmlContentType = true,
        )
        try {
            if (resp.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${resp.responseCode} fetching SimpleStreams index")
            }
            val body = SafeHttpsClient.readTextBounded(resp.connection, SafeHttpsClient.MAX_INDEX_JSON_BYTES)
            return parseSimpleStreamsVersions(body, productKey)
        } finally {
            resp.connection.disconnect()
        }
    }

    private fun pruneOldSimpleStreamsCaches(productKey: String, keepName: String) {
        val prefix = "${productKey.replace(':', '_')}_"
        paths.cacheRoot.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && f.name != keepName && f.name.endsWith("_rootfs.tar.xz")) {
                runCatching { f.delete() }
            }
        }
    }

    private fun simpleStreamsCacheName(productKey: String, version: String): String =
        "${productKey.replace(':', '_')}_${version.replace(':', '_')}_rootfs.tar.xz"

    private fun downloadPinnedWithFallback(
        spec: DistroSpec,
        fileName: String,
        expectedSha256: String,
        candidates: List<DistroMirrorPreset>,
        urlBuilder: (DistroMirrorPreset) -> String?,
        onProgress: (ProgressEvent) -> Unit,
    ): File {
        checkCachedVerifiedFile(fileName, expectedSha256)?.let { cached ->
            onProgress(ProgressEvent.UsingCachedDistro(spec.displayName))
            return cached
        }
        var lastError: Throwable? = null
        val usable = candidates.mapNotNull { p -> urlBuilder(p)?.let { p to it } }
        for ((idx, pair) in usable.withIndex()) {
            val (preset, url) = pair
            try {
                return downloadVerifiedFile(
                    urlStr = url,
                    fileName = fileName,
                    expectedSha256 = expectedSha256,
                    label = spec.displayName,
                    mirrorLabel = preset.displayNameEn,
                    onProgress = onProgress,
                )
            } catch (ie: InterruptedIOException) {
                throw ie
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Error) {
                throw err
            } catch (t: Throwable) {
                if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Download cancelled")
                }
                lastError = t
                val next = usable.getOrNull(idx + 1)?.first
                if (next != null) {
                    onProgress(
                        ProgressEvent.DistroMirrorFallback(
                            fromMirror = preset.displayNameEn,
                            toMirror = next.displayNameEn,
                            detail = t.message.orEmpty().take(80),
                        )
                    )
                }
            }
        }
        throw lastError ?: IllegalStateException("No download mirror available for ${spec.displayName}")
    }

    private fun downloadSimpleStreamsWithFallback(
        spec: DistroSpec,
        productKey: String,
        candidates: List<DistroMirrorPreset>,
        onProgress: (ProgressEvent) -> Unit,
    ): File {
        val officialBase = DistroMirrorCatalog.OFFICIAL.lxcImagesBase!!
        val primary = candidates.firstOrNull() ?: DistroMirrorCatalog.OFFICIAL
        onProgress(ProgressEvent.QueryingDistroIndex(productKey, primary.displayNameEn))

        // Fetch Official SimpleStreams in parallel with primary mirror (short timeout so blocked networks don't stall)
        var officialVersions: Map<String, SimpleStreamsRootfsItem>? = null
        var primaryVersions: Map<String, SimpleStreamsRootfsItem>? = null
        var primaryIndexErr: Throwable? = null

        if (primary.id != DistroMirrorCatalog.ID_OFFICIAL && primary.lxcImagesBase != null) {
            val pool = Executors.newFixedThreadPool(2)
            try {
                val offFut = pool.submit(Callable {
                    runCatching { fetchSimpleStreamsIndex(officialBase, productKey, 5_000, 8_000) }.getOrNull()
                })
                val mirFut = pool.submit(Callable {
                    runCatching { fetchSimpleStreamsIndex(primary.lxcImagesBase, productKey, 10_000, 15_000) }
                })
                officialVersions = offFut.get()
                val mirRes = mirFut.get()
                primaryVersions = mirRes.getOrNull()
                primaryIndexErr = mirRes.exceptionOrNull()
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Download cancelled")
            } finally {
                pool.shutdownNow()
            }
        } else {
            officialVersions = fetchSimpleStreamsIndex(officialBase, productKey, 15_000, 25_000)
        }

        // Prefer already-cached official latest build so a lagging mirror never forces an unnecessary re-download!
        officialVersions?.keys?.sorted()?.lastOrNull()?.let { latestOffVer ->
            val offItem = officialVersions.getValue(latestOffVer)
            val cacheName = simpleStreamsCacheName(productKey, latestOffVer)
            checkCachedVerifiedFile(cacheName, offItem.sha256)?.let { cached ->
                onProgress(ProgressEvent.UsingCachedDistro(spec.displayName))
                return cached
            }
        }

        var lastError: Throwable? = primaryIndexErr
        for ((idx, preset) in candidates.withIndex()) {
            val base = preset.lxcImagesBase ?: continue
            try {
                val versions = when {
                    preset.id == DistroMirrorCatalog.ID_OFFICIAL -> {
                        officialVersions ?: fetchSimpleStreamsIndex(base, productKey, 15_000, 25_000).also {
                            officialVersions = it
                        }
                    }
                    preset.id == primary.id && primaryVersions != null -> primaryVersions
                    preset.id == primary.id && primaryIndexErr != null -> throw primaryIndexErr
                    else -> fetchSimpleStreamsIndex(base, productKey, 10_000, 15_000)
                }
                val choice = if (preset.id == DistroMirrorCatalog.ID_OFFICIAL) {
                    val latest = versions.keys.sorted().last()
                    val item = versions.getValue(latest)
                    CrossVerifiedSimpleStreamsChoice(latest, item.relPath, item.sha256, crossVerifiedOfficial = true)
                } else {
                    selectCrossVerifiedVersion(versions, officialVersions)
                        ?: throw IllegalStateException("No matching build version on ${preset.displayNameEn}")
                }
                val safeName = simpleStreamsCacheName(productKey, choice.version)
                val fileUrl = "${base.trimEnd('/')}/${choice.relPath}"
                val verified = downloadVerifiedFile(
                    urlStr = fileUrl,
                    fileName = safeName,
                    expectedSha256 = choice.sha256,
                    label = spec.displayName,
                    mirrorLabel = preset.displayNameEn,
                    onProgress = onProgress,
                )
                pruneOldSimpleStreamsCaches(productKey, safeName)
                return verified
            } catch (ie: InterruptedIOException) {
                throw ie
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Error) {
                throw err
            } catch (t: Throwable) {
                if (t is InterruptedException || Thread.currentThread().isInterrupted) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Download cancelled")
                }
                lastError = t
                val next = candidates.getOrNull(idx + 1)
                if (next != null) {
                    onProgress(
                        ProgressEvent.DistroMirrorFallback(
                            fromMirror = preset.displayNameEn,
                            toMirror = next.displayNameEn,
                            detail = t.message.orEmpty().take(80),
                        )
                    )
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to download ${spec.displayName}")
    }

    /**
     * Download & SHA-256-verify any supported official distro in [DISTRO_CATALOG] for the native
     * kernel ABI using the preferred built-in mirror with automatic fallback to Official upstream.
     */
    fun downloadAndVerifyDistro(
        distroId: String,
        mirrorId: String = DistroMirrorCatalog.ID_OFFICIAL,
        onProgress: (ProgressEvent) -> Unit,
    ): Pair<DistroSpec, File> {
        val spec = DISTRO_CATALOG.firstOrNull { it.id == distroId }
            ?: throw IllegalArgumentException("Unknown distro id: $distroId")
        val arch = VaultPaths.deviceArch()
        val debArch = if (arch == "aarch64") "arm64" else "amd64"
        val candidates = DistroMirrorCatalog.rootfsCandidatesFor(distroId, mirrorId)

        val file = when (distroId) {
            DistroMirrorCatalog.DISTRO_ALPINE -> {
                val fileName = "alpine-minirootfs-3.21.3-$arch.tar.gz"
                val sha = ALPINE_3_21_3_SHA256[arch]
                    ?: throw IllegalStateException("Unsupported arch for Alpine: $arch")
                downloadPinnedWithFallback(
                    spec = spec,
                    fileName = fileName,
                    expectedSha256 = sha,
                    candidates = candidates,
                    urlBuilder = { p -> p.alpineBase?.let { "${it.trimEnd('/')}/v3.21/releases/$arch/$fileName" } },
                    onProgress = onProgress,
                )
            }
            DistroMirrorCatalog.DISTRO_UBUNTU -> {
                val fileName = "ubuntu-base-24.04.5-base-$debArch.tar.gz"
                val sha = UBUNTU_24_04_5_SHA256[arch]
                    ?: throw IllegalStateException("Unsupported arch for Ubuntu 24.04: $arch")
                downloadPinnedWithFallback(
                    spec = spec,
                    fileName = fileName,
                    expectedSha256 = sha,
                    candidates = candidates,
                    urlBuilder = { p -> p.ubuntuCdimageBase?.let { "${it.trimEnd('/')}/releases/24.04/release/$fileName" } },
                    onProgress = onProgress,
                )
            }
            DistroMirrorCatalog.DISTRO_DEBIAN_13 -> downloadSimpleStreamsWithFallback(
                spec = spec,
                productKey = "debian:trixie:$debArch:default",
                candidates = candidates,
                onProgress = onProgress,
            )
            DistroMirrorCatalog.DISTRO_DEBIAN_12 -> downloadSimpleStreamsWithFallback(
                spec = spec,
                productKey = "debian:bookworm:$debArch:default",
                candidates = candidates,
                onProgress = onProgress,
            )
            DistroMirrorCatalog.DISTRO_ARCH -> downloadSimpleStreamsWithFallback(
                spec = spec,
                productKey = "archlinux:current:$debArch:default",
                candidates = candidates,
                onProgress = onProgress,
            )
            else -> throw IllegalArgumentException("Unsupported distro: $distroId")
        }
        return spec to file
    }

    fun copySafTarballToCache(input: InputStream, nameHint: String): File {
        val safe = nameHint.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "imported_rootfs.tar.gz" }
        val dst = File(paths.cacheRoot, safe)
        input.use { inp ->
            dst.outputStream().use { out ->
                inp.copyTo(out)
            }
        }
        return dst
    }
}
