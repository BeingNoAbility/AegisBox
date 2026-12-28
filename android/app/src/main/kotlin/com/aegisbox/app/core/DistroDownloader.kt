package com.aegisbox.app.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Official multi-distro rootfs catalog, SHA-256 verified HTTPS downloads, LinuxContainers
 * SimpleStreams resolver, and SAF tarball staging into `vault/cache/`.
 */
class DistroDownloader(private val paths: VaultPaths) {
    companion object {
        private const val LXC_SIMPLESTREAMS_URL =
            "https://images.linuxcontainers.org/streams/v1/images.json"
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
    }

    private fun downloadVerifiedFile(
        urlStr: String,
        fileName: String,
        expectedSha256: String,
        label: String,
        onProgress: (String) -> Unit,
    ): File {
        val outFile = File(paths.cacheRoot, fileName)
        if (outFile.exists() && outFile.length() > 1_000_000L) {
            if (VaultPaths.sha256Hex(outFile).equals(expectedSha256, ignoreCase = true)) {
                onProgress("Using SHA-256 verified cached $fileName")
                return outFile
            }
            outFile.delete()
        }

        if (paths.cacheRoot.usableSpace < 512L * 1024L * 1024L) {
            throw IllegalStateException("Insufficient free space on /data to cache $label (< 512 MiB)")
        }

        val tmpFile = File(paths.cacheRoot, "$fileName.part")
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
                        if (Thread.currentThread().isInterrupted) {
                            throw java.io.InterruptedIOException("Download cancelled")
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
                                val pct = ((downloaded * 100L) / contentLength).coerceIn(0, 100)
                                val totMb = contentLength / (1024.0 * 1024.0)
                                onProgress(
                                    String.format(
                                        Locale.US,
                                        "Downloading %s: %d%% (%.1f / %.1f MB)",
                                        label,
                                        pct,
                                        mb,
                                        totMb,
                                    )
                                )
                            } else {
                                onProgress(String.format(Locale.US, "Downloading %s: %.1f MB", label, mb))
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

        val root = Json.parseToJsonElement(body).jsonObject
        val products = root["products"]?.jsonObject
            ?: throw IllegalStateException("SimpleStreams index missing 'products'")
        val prod = products[productKey]?.jsonObject
            ?: throw IllegalStateException("Product '$productKey' not found in LinuxContainers index")
        val versions = prod["versions"]?.jsonObject
            ?: throw IllegalStateException("No versions map for $productKey")
        val latestVer = versions.keys.sorted().lastOrNull()
            ?: throw IllegalStateException("No builds available for $productKey")
        val items = versions[latestVer]?.jsonObject?.get("items")?.jsonObject
            ?: throw IllegalStateException("Missing items for $productKey/$latestVer")
        val rootfsItem = items["root.tar.xz"]?.jsonObject
            ?: throw IllegalStateException("root.tar.xz missing for $productKey/$latestVer")
        val relPath = rootfsItem["path"]?.jsonPrimitive?.content.orEmpty()
        if (!relPath.startsWith("images/") || relPath.contains("..") || relPath.contains("://")) {
            throw SecurityException("Suspicious SimpleStreams path rejected: $relPath")
        }
        val sha256 = rootfsItem["sha256"]?.jsonPrimitive?.content.orEmpty()
        if (!SHA256_HEX_RE.matches(sha256)) {
            throw SecurityException("Invalid SHA-256 digest in SimpleStreams index")
        }
        val url = "https://images.linuxcontainers.org/$relPath"
        val prefix = "${productKey.replace(':', '_')}_"
        val safeName = "${prefix}${latestVer.replace(':', '_')}_rootfs.tar.xz"
        // Prune stale older cached tarballs for the same distro product so vault/cache never grows unboundedly
        paths.cacheRoot.listFiles()?.forEach { f ->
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
        val arch = VaultPaths.deviceArch()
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
