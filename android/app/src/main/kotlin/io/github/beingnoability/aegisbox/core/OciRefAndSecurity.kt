package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

data class ParsedOciRef(
    val registry: String,
    val repository: String,
    val reference: String,
    val canonicalName: String,
)

/**
 * Pure-Kotlin OCI image reference parser, CVE-2020-15157 cross-origin Authorization guard,
 * path-traversal containment helper, OS/arch validator, exposed-port parser, and OCI
 * `Config.Healthcheck` parser (zero `android.*` or `org.json` dependencies).
 */
object OciRefAndSecurity {
    const val ACCEPT_MANIFESTS =
        "application/vnd.oci.image.index.v1+json, " +
            "application/vnd.docker.distribution.manifest.list.v2+json, " +
            "application/vnd.oci.image.manifest.v1+json, " +
            "application/vnd.docker.distribution.manifest.v2+json"

    const val MAX_ARCHIVE_IMPORT_BYTES = 2L * 1024L * 1024L * 1024L // 2 GiB cap
    const val MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024 // 4 MiB cap for registry JSON
    const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L // 512 MiB reserve
    const val SPACE_CHECK_INTERVAL_BYTES = 16L * 1024L * 1024L
    const val MAX_ARCHIVE_ENTRIES = 10_000
    const val MAX_REDIRECTS = 6

    private val VALID_REF_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$")
    private val VALID_REPO_SEG_REGEX = Regex("^[a-zA-Z0-9._-]+$")

    fun parseImageRef(raw: String): ParsedOciRef {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any {
                it <= ' ' || it == '?' || it == '#' || it == '\\' || it.code == 0x7F
            }
        ) {
            throw IllegalArgumentException("Invalid OCI image reference: '$raw'")
        }

        val isDigestRef: Boolean
        val (namePart, refPart) = if (trimmed.contains("@sha256:")) {
            val idx = trimmed.indexOf("@sha256:")
            val beforeAt = trimmed.substring(0, idx)
            val digest = trimmed.substring(idx + 1)
            val normHex = normalizeSha256(digest)
            // Support canonical pinned form `name:tag@sha256:<hex>` by stripping `:tag` before query!
            val lastSlash = beforeAt.lastIndexOf('/')
            val lastColon = beforeAt.lastIndexOf(':')
            val strippedName = if (lastColon > lastSlash) beforeAt.substring(0, lastColon) else beforeAt
            isDigestRef = true
            strippedName to "sha256:$normHex"
        } else {
            isDigestRef = false
            val lastSlash = trimmed.lastIndexOf('/')
            val lastColon = trimmed.lastIndexOf(':')
            if (lastColon > lastSlash) {
                trimmed.substring(0, lastColon) to trimmed.substring(lastColon + 1)
            } else {
                trimmed to "latest"
            }
        }

        if (namePart.isEmpty() || refPart.isEmpty() || namePart.contains("..") || refPart.contains("..")) {
            throw IllegalArgumentException("Unsafe OCI reference: '$raw'")
        }
        if (!isDigestRef && !VALID_REF_REGEX.matches(refPart)) {
            throw IllegalArgumentException("Invalid OCI tag '$refPart' in '$raw'")
        }

        val parts = namePart.split('/')
        val (registry, repo) = if (parts.size == 1) {
            "registry-1.docker.io" to "library/${parts[0]}"
        } else if (parts[0].contains('.') || parts[0].contains(':') || parts[0] == "localhost") {
            val reg = if (parts[0] == "docker.io" || parts[0] == "index.docker.io") {
                "registry-1.docker.io"
            } else {
                parts[0]
            }
            val r = parts.drop(1).joinToString("/")
            val finalRepo = if (reg == "registry-1.docker.io" && !r.contains('/')) "library/$r" else r
            reg to finalRepo
        } else {
            "registry-1.docker.io" to namePart
        }

        if (registry.isEmpty() || repo.isEmpty() || registry.contains('@') ||
            repo.split('/').any { it.isEmpty() || !VALID_REPO_SEG_REGEX.matches(it) }
        ) {
            throw IllegalArgumentException("Malformed OCI registry or repository: '$raw'")
        }
        val sep = if (isDigestRef) "@" else ":"
        val display = if (registry == "registry-1.docker.io") {
            "${repo.removePrefix("library/")}$sep$refPart"
        } else {
            "$registry/$repo$sep$refPart"
        }
        return ParsedOciRef(registry, repo, refPart, display)
    }

    fun normalizeSha256(digest: String): String {
        val hex = digest.removePrefix("sha256:").lowercase()
        if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) {
            throw SecurityException("Invalid sha256 digest: $digest")
        }
        return hex
    }

    fun effectivePort(u: URL): Int = when {
        u.port > 0 -> u.port
        u.defaultPort > 0 -> u.defaultPort
        else -> 443
    }

    fun registryHostAndPort(registry: String): Pair<String, Int> {
        val trimmed = registry.trim().lowercase()
        val colon = trimmed.lastIndexOf(':')
        return if (colon > 0 && !trimmed.endsWith("]")) {
            val h = trimmed.substring(0, colon)
            val p = trimmed.substring(colon + 1).toIntOrNull() ?: 443
            h to p
        } else {
            trimmed to 443
        }
    }

    fun isSameOrigin(originHost: String, originPort: Int, targetUrl: URL): Boolean =
        targetUrl.host.equals(originHost, ignoreCase = true) && effectivePort(targetUrl) == originPort

    /**
     * CVE-2020-15157 cross-origin `Authorization` header policy:
     * - `Basic` credentials are ONLY emitted on `hop == 0` to the exact original `(host, port)`.
     * - `Bearer` tokens are stripped on ANY cross-host or cross-port redirect (S3/R2 presigned blobs).
     */
    fun computeAuthorizationHeader(
        hop: Int,
        sameOrigin: Boolean,
        basicAuth: Pair<String, String>?,
        bearerToken: String?,
    ): String? {
        if (!sameOrigin) return null
        if (hop == 0 && basicAuth != null) {
            val encoded = Base64.getEncoder().encodeToString(
                "${basicAuth.first}:${basicAuth.second}".toByteArray(Charsets.UTF_8)
            )
            return "Basic $encoded"
        }
        if (!bearerToken.isNullOrBlank()) {
            return "Bearer $bearerToken"
        }
        return null
    }

    fun isDisallowedAuthRealmHost(
        realmHost: String,
        targetRegistryHost: String,
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
    ): Boolean = LocalNetworkGuard.isDisallowedAuthRealmHost(
        realmHost = realmHost,
        targetRegistryHost = targetRegistryHost,
        resolver = resolver,
        localIpsOverride = localIpsOverride,
    )

    fun safeResolveChild(root: File, rel: String): File {
        val normalized = rel.replace('\\', '/')
        val clean = normalized.trimStart('/')
        if (clean.isEmpty() || clean.split('/').any { it == ".." }) {
            throw SecurityException("Archive path traversal rejected: $rel")
        }
        val rootCanon = root.canonicalFile
        val cand = File(rootCanon, clean).canonicalFile
        if (!cand.path.startsWith(rootCanon.path + File.separator)) {
            throw SecurityException("Archive path escaped staging root: $rel")
        }
        return cand
    }

    fun readBoundedUtf8(inp: InputStream, maxBytes: Int = MAX_JSON_RESPONSE_BYTES): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("OCI JSON payload exceeds ${maxBytes / (1024 * 1024)} MiB safety cap")
            }
            baos.write(buf, 0, n)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun jsonStringList(el: JsonElement?): List<String> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            if (item is JsonNull) null else (item as? JsonPrimitive)?.contentOrNull
        }
    }

    fun validateConfigOsArch(configRoot: JsonObject, targetArch: String, label: String): String {
        val imgOs = (configRoot["os"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
        val imgArch = (configRoot["architecture"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
        if (imgOs != "linux") {
            throw IllegalStateException(
                "Unsupported OCI OS '${imgOs.ifEmpty { "unknown" }}' for '$label' (expected linux)"
            )
        }
        if (imgArch != targetArch) {
            throw IllegalStateException(
                "Architecture mismatch for '$label': image is linux/${imgArch.ifEmpty { "unknown" }}, " +
                    "device requires linux/$targetArch"
            )
        }
        return imgArch
    }

    fun parseExposedPorts(cfgObj: JsonObject?): List<Int> {
        val ep = cfgObj?.get("ExposedPorts") as? JsonObject ?: return emptyList()
        val out = mutableListOf<Int>()
        for (k in ep.keys) {
            val portNum = k.substringBefore('/').toIntOrNull()
            if (portNum != null && portNum in 1..65535) {
                out.add(portNum)
            }
        }
        return out.sorted().distinct()
    }

    fun parseOciConfigHealthcheck(cfgObj: JsonObject?): OciHealthCheckConfig? {
        val hc = cfgObj?.get("Healthcheck") as? JsonObject ?: return null
        val testArr = hc["Test"] as? JsonArray ?: return null
        val items = testArr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotEmpty() }
        val cmd = when (items.firstOrNull()?.uppercase()) {
            null, "NONE" -> return null
            "CMD" -> items.drop(1).takeIf { it.isNotEmpty() && it.first().isNotBlank() } ?: return null
            "CMD-SHELL" -> {
                val shellCmd = items.drop(1).joinToString(" ").trim()
                if (shellCmd.isEmpty()) return null
                listOf("/bin/sh", "-c", shellCmd)
            }
            else -> items.takeIf { it.first().isNotBlank() } ?: return null
        }
        if (cmd.isEmpty()) return null

        fun nanosToSecs(key: String, def: Int, minVal: Int, maxVal: Int): Int {
            val ns = (hc[key] as? JsonPrimitive)?.longOrNull ?: 0L
            if (ns <= 0L) return def
            // Overflow-safe ceiling division (never wraps Long.MAX_VALUE to negative!)
            val secs = (ns - 1L) / 1_000_000_000L + 1L
            return secs.coerceIn(minVal.toLong(), maxVal.toLong()).toInt()
        }

        val retries = ((hc["Retries"] as? JsonPrimitive)?.intOrNull ?: 3).coerceIn(1, 20)
        return OciHealthCheckConfig(
            testCmd = cmd,
            tcpPort = null,
            intervalSecs = nanosToSecs("Interval", 30, 5, 300),
            timeoutSecs = nanosToSecs("Timeout", 10, 1, 60),
            startPeriodSecs = nanosToSecs("StartPeriod", 0, 0, 600),
            retries = retries,
        )
    }

    internal fun optObject(obj: JsonObject?, key: String): JsonObject? =
        obj?.get(key)?.takeUnless { it is JsonNull }?.jsonObject

    internal fun optArray(obj: JsonObject?, key: String): JsonArray? =
        obj?.get(key)?.takeUnless { it is JsonNull }?.jsonArray

    internal fun optString(obj: JsonObject?, key: String): String =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
}
