package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.GZIPInputStream

/**
 * Pure-Kotlin streaming POSIX/USTAR/GNU-LongName/PAX tar reader and offline `docker save` /
 * `oci-archive` SAF importer with strict tar-slip, symlink-escape, device-node, and disk-quota guards.
 */
class OciArchiveImporter(
    private val vault: VaultStore,
) {
    companion object {
        /**
         * Minimal, zero-dependency streaming POSIX/USTAR/GNU-LongName/PAX tar reader for outer
         * `docker save` / `oci-archive` bundles:
         * - Strictly confines all regular-file and hardlink paths inside `destRoot`.
         * - Explicitly rejects tar-slip (`..`), escaping symlinks, and oversized archives.
         * - Safely skips char/block devices, FIFOs, and non-escaping symlinks without creating them.
         */
        fun extractMinimalTar(
            inp: InputStream,
            destRoot: File,
            spaceCheckDir: File? = null,
            minFreeBytes: Long = OciRefAndSecurity.MIN_FREE_SPACE_BYTES,
        ) {
            val hdr = ByteArray(512)
            val buf = ByteArray(65536)
            var entries = 0
            var totalBytes = 0L
            var lastSpaceCheck = 0L
            var pendingLongName: String? = null
            var pendingPaxSize: Long? = null
            var pendingPaxLink: String? = null
            val destCanon = destRoot.canonicalFile

            fun readFully(target: ByteArray, len: Int): Boolean {
                var off = 0
                while (off < len) {
                    val n = inp.read(target, off, len - off)
                    if (n < 0) return false
                    off += n
                }
                return true
            }

            fun skipFully(count: Long) {
                var rem = count
                while (rem > 0) {
                    val chunk = minOf(rem, buf.size.toLong()).toInt()
                    val n = inp.read(buf, 0, chunk)
                    if (n <= 0) break
                    rem -= n
                }
            }

            fun parseOctal(b: ByteArray, off: Int, len: Int): Long {
                var end = off + len
                while (end > off && (b[end - 1].toInt() == 0 || b[end - 1].toInt() == ' '.code)) end--
                var start = off
                while (start < end && b[start].toInt() == ' '.code) start++
                if (start >= end) return 0L
                // GNU base-256 binary size encoding
                if ((b[start].toInt() and 0x80) != 0) {
                    var v = 0L
                    for (i in (start + 1) until (off + len)) {
                        v = (v shl 8) or (b[i].toInt() and 0xFF).toLong()
                    }
                    return v
                }
                val s = String(b, start, end - start, Charsets.US_ASCII)
                return s.toLongOrNull(8) ?: 0L
            }

            fun parseCString(b: ByteArray, off: Int, len: Int): String {
                var end = off
                while (end < off + len && b[end].toInt() != 0) end++
                return String(b, off, end - off, Charsets.UTF_8)
            }

            fun cleanConfinedRelative(raw: String, label: String): String {
                val normalized = raw.replace('\\', '/')
                val trimmed = normalized.trimStart('/').removePrefix("./")
                if (trimmed.isEmpty() || trimmed.split('/').any { it == ".." }) {
                    throw SecurityException("Tar-slip rejected in $label: $raw")
                }
                return trimmed
            }

            while (readFully(hdr, 512)) {
                if (hdr.all { it.toInt() == 0 }) break
                entries++
                if (entries > OciRefAndSecurity.MAX_ARCHIVE_ENTRIES) {
                    throw IllegalArgumentException(
                        "Archive exceeds max ${OciRefAndSecurity.MAX_ARCHIVE_ENTRIES} entries"
                    )
                }
                val typeFlag = hdr[156].toInt().toChar()
                val headerSize = parseOctal(hdr, 124, 12)
                if (headerSize < 0 || headerSize > OciRefAndSecurity.MAX_ARCHIVE_IMPORT_BYTES) {
                    throw IllegalArgumentException("Invalid archive entry size: $headerSize")
                }

                if (typeFlag == 'L') {
                    val pad = ((512L - (headerSize % 512L)) % 512L)
                    val data = ByteArray(headerSize.toInt().coerceAtMost(4096))
                    if (readFully(data, data.size)) {
                        pendingLongName = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    }
                    if (headerSize > data.size) skipFully(headerSize - data.size)
                    skipFully(pad)
                    continue
                }
                if (typeFlag == 'g') {
                    // Global PAX header: skip safely without clobbering per-entry path/size!
                    val pad = ((512L - (headerSize % 512L)) % 512L)
                    skipFully(headerSize + pad)
                    continue
                }
                if (typeFlag == 'x') {
                    val pad = ((512L - (headerSize % 512L)) % 512L)
                    if (headerSize <= 65536) {
                        val data = ByteArray(headerSize.toInt())
                        if (readFully(data, data.size)) {
                            val txt = String(data, Charsets.UTF_8)
                            for (line in txt.lines()) {
                                val sp = line.indexOf(' ')
                                if (sp <= 0) continue
                                val kv = line.substring(sp + 1)
                                when {
                                    kv.startsWith("path=") -> pendingLongName = kv.substring(5)
                                    kv.startsWith("size=") -> pendingPaxSize = kv.substring(5).toLongOrNull()
                                    kv.startsWith("linkpath=") -> pendingPaxLink = kv.substring(9)
                                }
                            }
                        }
                    } else {
                        skipFully(headerSize)
                    }
                    skipFully(pad)
                    continue
                }

                val size = pendingPaxSize ?: headerSize
                pendingPaxSize = null
                if (size < 0 || size > OciRefAndSecurity.MAX_ARCHIVE_IMPORT_BYTES) {
                    throw IllegalArgumentException("Invalid PAX archive entry size: $size")
                }
                val pad = ((512L - (size % 512L)) % 512L)

                val rawName = pendingLongName ?: run {
                    val prefix = parseCString(hdr, 345, 155)
                    val name = parseCString(hdr, 0, 100)
                    if (prefix.isNotEmpty()) "$prefix/$name" else name
                }
                pendingLongName = null

                val rawLink = pendingPaxLink ?: parseCString(hdr, 157, 100)
                pendingPaxLink = null

                if (typeFlag == '2') {
                    // Explicitly reject any escaping symlink (absolute target or `..` escaping destRoot);
                    // benign internal symlinks are safely ignored without creating filesystem symlinks.
                    val linkNorm = rawLink.replace('\\', '/')
                    if (linkNorm.startsWith("/") || linkNorm.split('/').any { it == ".." }) {
                        val cleanEntry = rawName.replace('\\', '/').trimStart('/').removePrefix("./")
                        val entryParent = File(destCanon, cleanEntry).parentFile?.canonicalFile ?: destCanon
                        val resolvedTarget = if (linkNorm.startsWith("/")) {
                            File(linkNorm).canonicalFile
                        } else {
                            File(entryParent, linkNorm).canonicalFile
                        }
                        if (!resolvedTarget.path.startsWith(destCanon.path + File.separator) &&
                            resolvedTarget != destCanon
                        ) {
                            throw SecurityException("Archive symlink escape rejected: $rawName -> $rawLink")
                        }
                    }
                    skipFully(size + pad)
                    continue
                }

                if (typeFlag == '1') {
                    // Confined hardlink to an already-extracted regular file
                    val cleanRel = cleanConfinedRelative(rawName, "hardlink entry")
                    val cleanLink = cleanConfinedRelative(rawLink, "hardlink target")
                    val outFile = File(destCanon, cleanRel).canonicalFile
                    val targetFile = File(destCanon, cleanLink).canonicalFile
                    if (!outFile.path.startsWith(destCanon.path + File.separator) ||
                        !targetFile.path.startsWith(destCanon.path + File.separator)
                    ) {
                        throw SecurityException("Archive hardlink escaped staging dir: $rawName -> $rawLink")
                    }
                    if (targetFile.isFile) {
                        outFile.parentFile?.mkdirs()
                        runCatching {
                            Files.createLink(outFile.toPath(), targetFile.toPath())
                        }.onFailure {
                            targetFile.copyTo(outFile, overwrite = true)
                        }
                    }
                    skipFully(size + pad)
                    continue
                }

                // Safely skip directories ('5'), char ('3') / block ('4') devices, FIFOs ('6'), etc.
                val isRegular = (typeFlag == '0' || typeFlag == '\u0000')
                if (!isRegular) {
                    if (typeFlag == '5') {
                        val normalized = rawName.replace('\\', '/').trimEnd('/')
                        if (normalized.split('/').any { it == ".." }) {
                            throw SecurityException("Tar-slip rejected in directory entry: $rawName")
                        }
                    }
                    skipFully(size + pad)
                    continue
                }

                val cleanRel = cleanConfinedRelative(rawName, "archive")
                val outFile = File(destCanon, cleanRel).canonicalFile
                if (!outFile.path.startsWith(destCanon.path + File.separator)) {
                    throw SecurityException("Archive entry escaped staging dir: $rawName")
                }
                outFile.parentFile?.mkdirs()

                var rem = size
                outFile.outputStream().use { out ->
                    while (rem > 0) {
                        val chunk = minOf(rem, buf.size.toLong()).toInt()
                        val n = inp.read(buf, 0, chunk)
                        if (n <= 0) throw IllegalStateException("Truncated tar entry: $rawName")
                        out.write(buf, 0, n)
                        rem -= n
                        totalBytes += n
                        if (totalBytes > OciRefAndSecurity.MAX_ARCHIVE_IMPORT_BYTES) {
                            throw IllegalArgumentException("Archive exceeded 2 GiB safety limit")
                        }
                        if (spaceCheckDir != null &&
                            totalBytes - lastSpaceCheck >= OciRefAndSecurity.SPACE_CHECK_INTERVAL_BYTES
                        ) {
                            lastSpaceCheck = totalBytes
                            if (spaceCheckDir.usableSpace < minFreeBytes) {
                                throw IllegalStateException(
                                    "Aborted archive import: /data free space dropped below 512 MiB"
                                )
                            }
                        }
                    }
                }
                skipFully(pad)
            }
        }
    }

    private fun ociArch(): String = when (vault.deviceArch()) {
        "x86_64" -> "amd64"
        else -> "arm64"
    }

    fun importArchiveTar(
        input: InputStream,
        nameHint: String,
        onProgress: (ProgressEvent) -> Unit,
    ): OciImageRecord {
        if (vault.ociBlobsDir.usableSpace < OciRefAndSecurity.MIN_FREE_SPACE_BYTES) {
            throw IllegalStateException("Insufficient free space on /data for OCI archive import (< 512 MiB)")
        }
        val stageDir = File(vault.ociCacheRoot, "tmp_import_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            onProgress(ProgressEvent.ImportingArchive(ProgressEvent.ArchiveStage.UNPACKING))
            val bis = BufferedInputStream(input, 65536)
            bis.mark(4)
            val b0 = bis.read()
            val b1 = bis.read()
            bis.reset()
            val tarStream: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
                GZIPInputStream(bis, 65536)
            } else {
                bis
            }
            extractMinimalTar(tarStream, stageDir, spaceCheckDir = vault.ociBlobsDir)

            val ociIndex = File(stageDir, "index.json")
            val dockerManifest = File(stageDir, "manifest.json")

            val record = when {
                dockerManifest.isFile -> importDockerSaveDir(stageDir, dockerManifest, nameHint, onProgress)
                ociIndex.isFile -> importOciArchiveDir(stageDir, ociIndex, nameHint, onProgress)
                else -> throw IllegalArgumentException(
                    "Archive missing manifest.json (docker save) and index.json (oci-archive)"
                )
            }
            vault.saveOrReplaceOciImage(record)
            onProgress(
                ProgressEvent.ImportingArchive(
                    stage = ProgressEvent.ArchiveStage.COMPLETE,
                    ref = record.reference,
                    layerCount = record.layerDigests.size,
                ),
            )
            return record
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun ingestFileAsBlob(
        src: File,
        expectedHex: String? = null,
        ingestedByCanon: MutableMap<String, Pair<String, Long>>? = null,
    ): Pair<String, Long> {
        val canonPath = src.canonicalPath
        ingestedByCanon?.get(canonPath)?.let { cached ->
            if (expectedHex != null && !cached.first.removePrefix("sha256:").equals(expectedHex, ignoreCase = true)) {
                throw SecurityException("Duplicate archive blob digest mismatch for $canonPath")
            }
            return cached
        }
        val actualHex = OciRefAndSecurity.sha256File(src)
        if (expectedHex != null && !actualHex.equals(expectedHex, ignoreCase = true)) {
            throw SecurityException("Archive blob SHA-256 mismatch (expected=$expectedHex, got=$actualHex)")
        }
        val dst = File(vault.ociBlobsDir, actualHex)
        if (!dst.exists() || dst.length() != src.length()) {
            if (!src.renameTo(dst)) {
                val tmp = File(vault.ociBlobsDir, "$actualHex.part")
                try {
                    src.copyTo(tmp, overwrite = true)
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = true)
                        tmp.delete()
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
            }
        }
        val res = "sha256:$actualHex" to dst.length()
        ingestedByCanon?.put(canonPath, res)
        return res
    }

    private fun importDockerSaveDir(
        stageDir: File,
        manifestFile: File,
        nameHint: String,
        onProgress: (ProgressEvent) -> Unit,
    ): OciImageRecord {
        if (manifestFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("docker save manifest.json exceeds 4 MiB safety cap")
        }
        val arr = Json.parseToJsonElement(manifestFile.readText(Charsets.UTF_8)).jsonArray
        if (arr.isEmpty()) throw IllegalArgumentException("Empty docker save manifest.json")
        val item = arr[0].jsonObject
        val repoTag = OciRefAndSecurity.jsonStringList(item["RepoTags"]).firstOrNull()?.takeIf { it.isNotBlank() }
            ?: nameHint.substringBeforeLast('.').ifBlank { "imported-oci:latest" }
        val cfgFile = OciRefAndSecurity.safeResolveChild(stageDir, OciRefAndSecurity.optString(item, "Config"))
        if (cfgFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("docker save config JSON exceeds 4 MiB safety cap")
        }
        val cfgRoot = Json.parseToJsonElement(cfgFile.readText(Charsets.UTF_8)).jsonObject
        val verifiedArch = OciRefAndSecurity.validateConfigOsArch(cfgRoot, ociArch(), repoTag)
        val cfgObj = OciRefAndSecurity.optObject(cfgRoot, "config")
        val ingestedByCanon = HashMap<String, Pair<String, Long>>()
        val (cfgDigest, cfgSize) = ingestFileAsBlob(cfgFile, null, ingestedByCanon)

        val layers = OciRefAndSecurity.jsonStringList(item["Layers"])
        val layerDigests = mutableListOf<String>()
        var totalBytes = cfgSize
        for ((i, relLayer) in layers.withIndex()) {
            onProgress(ProgressEvent.VerifyingLayer(i + 1, layers.size))
            val lf = OciRefAndSecurity.safeResolveChild(stageDir, relLayer)
            val (dig, sz) = ingestFileAsBlob(lf, null, ingestedByCanon)
            layerDigests.add(dig)
            totalBytes += sz
        }

        return OciImageRecord(
            id = "img_${System.currentTimeMillis()}_${cfgDigest.removePrefix("sha256:").take(8)}",
            reference = repoTag,
            arch = verifiedArch,
            configDigest = cfgDigest,
            layerDigests = layerDigests,
            entrypoint = OciRefAndSecurity.jsonStringList(cfgObj?.get("Entrypoint")),
            cmd = OciRefAndSecurity.jsonStringList(cfgObj?.get("Cmd")),
            env = OciRefAndSecurity.jsonStringList(cfgObj?.get("Env")),
            workingDir = OciRefAndSecurity.optString(cfgObj, "WorkingDir"),
            user = OciRefAndSecurity.optString(cfgObj, "User"),
            exposedPorts = OciRefAndSecurity.parseExposedPorts(cfgObj),
            totalBytes = totalBytes,
            healthcheck = OciRefAndSecurity.parseOciConfigHealthcheck(cfgObj),
        )
    }

    private fun importOciArchiveDir(
        stageDir: File,
        indexFile: File,
        nameHint: String,
        onProgress: (ProgressEvent) -> Unit,
    ): OciImageRecord {
        if (indexFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive index.json exceeds 4 MiB safety cap")
        }
        val idx = Json.parseToJsonElement(indexFile.readText(Charsets.UTF_8)).jsonObject
        val manifests = OciRefAndSecurity.optArray(idx, "manifests")
            ?: throw IllegalArgumentException("Empty oci-archive index.json")
        if (manifests.isEmpty()) throw IllegalArgumentException("Empty oci-archive index.json")
        val targetArch = ociArch()

        var first = manifests[0].jsonObject
        for (el in manifests) {
            val m = el.jsonObject
            val plat = OciRefAndSecurity.optObject(m, "platform") ?: continue
            if (OciRefAndSecurity.optString(plat, "os") == "linux" &&
                OciRefAndSecurity.optString(plat, "architecture") == targetArch
            ) {
                first = m
                break
            }
        }
        val annotations = OciRefAndSecurity.optObject(first, "annotations")
        val refName = OciRefAndSecurity.optString(annotations, "org.opencontainers.image.ref.name")
            .takeIf { it.isNotBlank() }
            ?: nameHint.substringBeforeLast('.').ifBlank { "oci-archive:latest" }
        val manifestHex = OciRefAndSecurity.normalizeSha256(OciRefAndSecurity.optString(first, "digest"))
        val topManifestFile = OciRefAndSecurity.safeResolveChild(stageDir, "blobs/sha256/$manifestHex")
        if (topManifestFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive manifest exceeds 4 MiB safety cap")
        }
        var manifestJson = Json.parseToJsonElement(topManifestFile.readText(Charsets.UTF_8)).jsonObject
        OciRefAndSecurity.optArray(manifestJson, "manifests")?.let { sub ->
            var pickHex: String? = null
            for (el in sub) {
                val m = el.jsonObject
                val plat = OciRefAndSecurity.optObject(m, "platform") ?: continue
                val os = OciRefAndSecurity.optString(plat, "os")
                val arch = OciRefAndSecurity.optString(plat, "architecture")
                val variant = OciRefAndSecurity.optString(plat, "variant")
                if (os == "linux" && arch == targetArch) {
                    val digestHex = OciRefAndSecurity.normalizeSha256(OciRefAndSecurity.optString(m, "digest"))
                    if (targetArch != "arm64" || variant.isEmpty() || variant == "v8") {
                        pickHex = digestHex
                        break
                    }
                    if (pickHex == null) pickHex = digestHex
                }
            }
            val chosenHex = pickHex
                ?: throw IllegalStateException("OCI archive '$refName' contains no linux/$targetArch manifest")
            val subFile = OciRefAndSecurity.safeResolveChild(stageDir, "blobs/sha256/$chosenHex")
            if (subFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
                throw IllegalArgumentException("oci-archive sub-manifest exceeds 4 MiB safety cap")
            }
            manifestJson = Json.parseToJsonElement(subFile.readText(Charsets.UTF_8)).jsonObject
        }

        val cfgDigestRaw = OciRefAndSecurity.optString(OciRefAndSecurity.optObject(manifestJson, "config"), "digest")
        val cfgHex = OciRefAndSecurity.normalizeSha256(cfgDigestRaw)
        val cfgFile = OciRefAndSecurity.safeResolveChild(stageDir, "blobs/sha256/$cfgHex")
        if (cfgFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive config JSON exceeds 4 MiB safety cap")
        }
        val cfgRoot = Json.parseToJsonElement(cfgFile.readText(Charsets.UTF_8)).jsonObject
        val verifiedArch = OciRefAndSecurity.validateConfigOsArch(cfgRoot, targetArch, refName)
        val cfgObj = OciRefAndSecurity.optObject(cfgRoot, "config")
        val ingestedByCanon = HashMap<String, Pair<String, Long>>()
        val (cfgDigest, cfgSize) = ingestFileAsBlob(cfgFile, cfgHex, ingestedByCanon)

        val layersArr = OciRefAndSecurity.optArray(manifestJson, "layers")
            ?: throw IllegalArgumentException("oci-archive manifest missing layers")
        val layerDigests = mutableListOf<String>()
        var totalBytes = cfgSize
        for ((i, el) in layersArr.withIndex()) {
            val lHex = OciRefAndSecurity.normalizeSha256(OciRefAndSecurity.optString(el.jsonObject, "digest"))
            onProgress(ProgressEvent.VerifyingLayer(i + 1, layersArr.size))
            val lf = OciRefAndSecurity.safeResolveChild(stageDir, "blobs/sha256/$lHex")
            val (dig, sz) = ingestFileAsBlob(lf, lHex, ingestedByCanon)
            layerDigests.add(dig)
            totalBytes += sz
        }

        return OciImageRecord(
            id = "img_${System.currentTimeMillis()}_${cfgHex.take(8)}",
            reference = refName,
            arch = verifiedArch,
            configDigest = cfgDigest,
            layerDigests = layerDigests,
            entrypoint = OciRefAndSecurity.jsonStringList(cfgObj?.get("Entrypoint")),
            cmd = OciRefAndSecurity.jsonStringList(cfgObj?.get("Cmd")),
            env = OciRefAndSecurity.jsonStringList(cfgObj?.get("Env")),
            workingDir = OciRefAndSecurity.optString(cfgObj, "WorkingDir"),
            user = OciRefAndSecurity.optString(cfgObj, "User"),
            exposedPorts = OciRefAndSecurity.parseExposedPorts(cfgObj),
            totalBytes = totalBytes,
            healthcheck = OciRefAndSecurity.parseOciConfigHealthcheck(cfgObj),
        )
    }
}
