package com.aegisbox.app.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

data class ParsedOciRef(
    val registry: String,
    val repository: String,
    val reference: String,
    val canonicalName: String,
)

/**
 * Unprivileged App-side OCI Distribution Spec v1.1 Registry Puller & `docker save` / `oci-archive` SAF Importer.
 *
 * Security & Architecture Invariants:
 * 1. Runs 100% inside the unprivileged Android App process (`UID 10xxx`) so TLS, system CA roots,
 *    Private DNS, and Android `VpnService` work natively with ZERO privileged network access!
 * 2. Deduplicated content-addressed blob cache strictly under `/data/user/0/<pkg>/files/vault/oci_cache/blobs/sha256/`.
 * 3. Every config & layer blob is streamed through SHA-256 verification before atomic rename into cache;
 *    cross-host redirects (e.g. Docker Hub -> Cloudflare R2 / S3 presigned URLs) strip `Authorization`
 *    headers and enforce HTTPS!
 * 4. Pure-Kotlin streaming POSIX/USTAR/PAX tar reader for `docker save` (`manifest.json`) and
 *    `oci-archive` (`index.json`) SAF imports with tar-slip rejection and size caps.
 */
class OciRegistryClient(
    private val vault: VaultManager,
    private val secretStore: OciSecretStore? = null,
) {
    companion object {
        private const val ACCEPT_MANIFESTS =
            "application/vnd.oci.image.index.v1+json, " +
                "application/vnd.docker.distribution.manifest.list.v2+json, " +
                "application/vnd.oci.image.manifest.v1+json, " +
                "application/vnd.docker.distribution.manifest.v2+json"

        private const val MAX_ARCHIVE_IMPORT_BYTES = 2L * 1024L * 1024L * 1024L // 2 GiB cap
        private const val MAX_JSON_RESPONSE_BYTES = 4 * 1024 * 1024 // 4 MiB cap for registry JSON
        private const val MIN_FREE_SPACE_BYTES = 512L * 1024L * 1024L // 512 MiB reserve
        private const val SPACE_CHECK_INTERVAL_BYTES = 16L * 1024L * 1024L
        private const val MAX_ARCHIVE_ENTRIES = 10_000
        private const val MAX_REDIRECTS = 6
        private val VALID_REF_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$")
        private val VALID_REPO_SEG_REGEX = Regex("^[a-zA-Z0-9._-]+$")

        fun parseImageRef(raw: String): ParsedOciRef {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it <= ' ' || it == '?' || it == '#' || it == '\\' }) {
                throw IllegalArgumentException("Invalid OCI image reference: '$raw'")
            }

            val isDigestRef: Boolean
            val (namePart, refPart) = if (trimmed.contains("@sha256:")) {
                val idx = trimmed.indexOf("@sha256:")
                val beforeAt = trimmed.substring(0, idx)
                val digest = trimmed.substring(idx + 1)
                normalizeSha256(digest) // Validates exact sha256:<64hex>
                // Support canonical pinned form `name:tag@sha256:<hex>` by stripping `:tag` before query!
                val lastSlash = beforeAt.lastIndexOf('/')
                val lastColon = beforeAt.lastIndexOf(':')
                val strippedName = if (lastColon > lastSlash) beforeAt.substring(0, lastColon) else beforeAt
                isDigestRef = true
                strippedName to "sha256:${normalizeSha256(digest)}"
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

        private fun effectivePort(u: URL): Int = when {
            u.port > 0 -> u.port
            u.defaultPort > 0 -> u.defaultPort
            else -> 443
        }

        private fun registryHostAndPort(registry: String): Pair<String, Int> {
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

        /**
         * CVE-2020-15157 & anti-SSRF guard for auth `realm` AND every HTTPS redirect hop:
         * - Always blocks loopback (`127.0.0.0/8`, `::1`), `0.0.0.0/8`, broadcast (`255.255.255.255`),
         *   link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`), multicast, host NIC IPs,
         *   and IPv4-mapped IPv6 equivalents (`::ffff:x.x.x.x`).
         * - Blocks RFC1918 / IPv6 ULA (`fc00::/7`) / CGNAT (`100.64.0.0/10`) UNLESS `realmHost`
         *   exactly matches `targetRegistryHost`.
         */
        private fun isDisallowedAuthRealmHost(realmHost: String, targetRegistryHost: String): Boolean {
            val cleanRealm = realmHost.trim().lowercase().trim('[', ']')
            val cleanTarget = targetRegistryHost.trim().lowercase().trim('[', ']')
            if (cleanRealm.isEmpty() || cleanRealm == "localhost" ||
                cleanRealm.endsWith(".localhost") || cleanRealm.endsWith(".local")
            ) {
                return true
            }
            val sameHost = cleanRealm == cleanTarget
            val addrs = runCatching { InetAddress.getAllByName(cleanRealm) }.getOrNull() ?: return true
            if (addrs.isEmpty()) return true
            for (addr in addrs) {
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress ||
                    addr.isLinkLocalAddress || addr.isMulticastAddress
                ) {
                    return true
                }
                if (runCatching { NetworkInterface.getByInetAddress(addr) != null }.getOrDefault(false)) {
                    return true
                }
                val raw = addr.address
                // Unpack IPv4-mapped IPv6 (::ffff:a.b.c.d) so mapped loopback/metadata/private IPs are caught identically!
                val v4: ByteArray? = when {
                    raw.size == 4 -> raw
                    raw.size == 16 &&
                        (0..9).all { raw[it].toInt() == 0 } &&
                        (raw[10].toInt() and 0xFF) == 0xFF &&
                        (raw[11].toInt() and 0xFF) == 0xFF -> raw.copyOfRange(12, 16)
                    else -> null
                }
                if (v4 != null) {
                    val b0 = v4[0].toInt() and 0xFF
                    val b1 = v4[1].toInt() and 0xFF
                    val b2 = v4[2].toInt() and 0xFF
                    val b3 = v4[3].toInt() and 0xFF
                    // Unconditionally disallowed: 0.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16, 224.0.0.0/4, 240.0.0.0/4 (incl. 255.255.255.255)
                    if (b0 == 0 || b0 == 127 || (b0 == 169 && b1 == 254) || b0 >= 224) {
                        return true
                    }
                    val mappedV4Addr = runCatching { InetAddress.getByAddress(v4) }.getOrNull()
                    if (mappedV4Addr != null &&
                        runCatching { NetworkInterface.getByInetAddress(mappedV4Addr) != null }.getOrDefault(false)
                    ) {
                        return true
                    }
                    val isPrivateV4 = (b0 == 10) ||
                        (b0 == 172 && b1 in 16..31) ||
                        (b0 == 192 && b1 == 168) ||
                        (b0 == 100 && (b1 and 0xC0) == 64)
                    if (isPrivateV4 && !sameHost) {
                        return true
                    }
                    // Guard unused-variable lint cleanly
                    if (b2 < 0 || b3 < 0) return true
                } else if (raw.size == 16) {
                    val isUla = (raw[0].toInt() and 0xFE) == 0xFC
                    if (isUla && !sameHost) {
                        return true
                    }
                }
            }
            return false
        }

        private fun readBoundedUtf8(inp: InputStream, maxBytes: Int = MAX_JSON_RESPONSE_BYTES): String {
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

        private fun parseOciConfigHealthcheck(cfgObj: JSONObject?): OciHealthCheckConfig? {
            val hc = cfgObj?.optJSONObject("Healthcheck") ?: return null
            val testArr = hc.optJSONArray("Test") ?: return null
            val items = (0 until testArr.length()).map { testArr.optString(it, "") }.filter { it.isNotEmpty() }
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
                val ns = hc.optLong(key, 0L)
                if (ns <= 0L) return def
                // Overflow-safe ceiling division (never wraps Long.MAX_VALUE to negative!)
                val secs = (ns - 1L) / 1_000_000_000L + 1L
                return secs.coerceIn(minVal.toLong(), maxVal.toLong()).toInt()
            }
            return OciHealthCheckConfig(
                testCmd = cmd,
                tcpPort = null,
                intervalSecs = nanosToSecs("Interval", 30, 5, 300),
                timeoutSecs = nanosToSecs("Timeout", 10, 1, 60),
                startPeriodSecs = nanosToSecs("StartPeriod", 0, 0, 600),
                retries = hc.optInt("Retries", 3).coerceIn(1, 20),
            )
        }

        private fun normalizeSha256(digest: String): String {
            val hex = digest.removePrefix("sha256:").lowercase()
            if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                throw SecurityException("Invalid sha256 digest: $digest")
            }
            return hex
        }
    }

    private fun ociArch(): String = when (vault.deviceArch()) {
        "x86_64" -> "amd64"
        else -> "arm64"
    }

    private data class HttpsOpenResult(
        val conn: HttpURLConnection,
        val sameOrigin: Boolean,
    )

    /**
     * Open an HTTPS URL following up to [MAX_REDIRECTS] redirects while enforcing CVE-2020-15157 & anti-SSRF:
     * - `Authorization: Basic` is sent ONLY on `hop == 0` (exact `(origHost, origPort)`, NEVER across redirects).
     * - `Authorization: Bearer` is stripped on any cross-host or cross-port redirect (S3/R2 blob URLs).
     * - Every redirect hop must remain strictly HTTPS, have zero `userInfo`, and pass `isDisallowedAuthRealmHost()`.
     * - Returns `sameOrigin` so callers NEVER answer a `401 WWW-Authenticate` challenge from a redirected host!
     */
    private fun openHttpsWithAuth(
        urlStr: String,
        targetRegistryHost: String,
        bearerToken: String?,
        accept: String? = null,
        basicAuth: Pair<String, String>? = null,
        connectTimeoutMs: Int = 20_000,
        allowRedirects: Boolean = true,
    ): HttpsOpenResult {
        var currentUrl = URL(urlStr)
        if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Only HTTPS OCI registries are permitted: $urlStr")
        }
        if (currentUrl.userInfo != null) {
            throw SecurityException("Refusing URL with embedded userInfo: $urlStr")
        }
        val origHost = currentUrl.host.lowercase()
        val origPort = effectivePort(currentUrl)

        for (hop in 0..MAX_REDIRECTS) {
            val sameOrigin = currentUrl.host.lowercase() == origHost && effectivePort(currentUrl) == origPort
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "AegisBox-OCI/1.1.1")
                if (accept != null) setRequestProperty("Accept", accept)
                if (hop == 0 && basicAuth != null && sameOrigin) {
                    val encoded = Base64.encodeToString(
                        "${basicAuth.first}:${basicAuth.second}".toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP,
                    )
                    setRequestProperty("Authorization", "Basic $encoded")
                } else if (!bearerToken.isNullOrBlank() && sameOrigin) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (!allowRedirects) {
                    throw SecurityException("Refusing redirect (HTTP $code) on auth/restricted endpoint")
                }
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect HTTP $code missing Location")
                val nextUrl = URL(currentUrl, loc)
                if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Refusing downgrade to non-HTTPS redirect: $nextUrl")
                }
                if (nextUrl.userInfo != null) {
                    throw SecurityException("Refusing redirect with embedded userInfo")
                }
                if (isDisallowedAuthRealmHost(nextUrl.host, targetRegistryHost)) {
                    throw SecurityException("Blocked SSRF/disallowed redirect host: ${nextUrl.host}")
                }
                currentUrl = nextUrl
                continue
            }
            return HttpsOpenResult(conn = conn, sameOrigin = sameOrigin)
        }
        throw IllegalStateException("Too many redirects fetching $urlStr")
    }

    private fun fetchBearerToken(
        wwwAuthHeader: String,
        targetRegistryHost: String,
        basicCreds: Pair<String, String>?,
        connectTimeoutMs: Int,
    ): String {
        val params = mutableMapOf<String, String>()
        val matcher = Regex("""([a-zA-Z0-9_-]+)="([^"]*)"""").findAll(wwwAuthHeader)
        for (m in matcher) {
            params[m.groupValues[1].lowercase()] = m.groupValues[2]
        }
        val realm = params["realm"] ?: throw IllegalStateException("Missing Bearer realm in WWW-Authenticate")
        val realmUrl = runCatching { URL(realm) }.getOrNull()
            ?: throw SecurityException("Malformed auth realm URL: $realm")
        if (!realmUrl.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Refusing non-HTTPS auth realm: $realm")
        }
        if (realmUrl.userInfo != null) {
            throw SecurityException("Refusing auth realm with embedded userInfo")
        }
        if (isDisallowedAuthRealmHost(realmUrl.host, targetRegistryHost)) {
            throw SecurityException("Blocked disallowed/SSRF auth realm host: ${realmUrl.host}")
        }
        val qs = buildList {
            params["service"]?.let { add("service=${URLEncoder.encode(it, "UTF-8")}") }
            params["scope"]?.let { add("scope=${URLEncoder.encode(it, "UTF-8")}") }
        }.joinToString("&")
        val authUrl = if (qs.isEmpty()) realm else if (realm.contains('?')) "$realm&$qs" else "$realm?$qs"
        // Strictly disable redirects on Bearer token endpoint (anti-SSRF + CVE-2020-15157!)
        val res = openHttpsWithAuth(
            urlStr = authUrl,
            targetRegistryHost = targetRegistryHost,
            bearerToken = null,
            accept = "application/json",
            basicAuth = basicCreds,
            connectTimeoutMs = connectTimeoutMs,
            allowRedirects = false,
        )
        val conn = res.conn
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Registry token auth failed: HTTP ${conn.responseCode}")
            }
            val body = conn.inputStream.use { readBoundedUtf8(it) }
            val json = JSONObject(body)
            return json.optString("token").ifBlank { json.optString("access_token") }
                .ifBlank { throw IllegalStateException("Empty Bearer token returned by $realm") }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchManifestJson(
        parsed: ParsedOciRef,
        refOrDigest: String,
        tokenHolder: MutableList<String?>,
        basicCreds: Pair<String, String>?,
        connectTimeoutMs: Int,
    ): JSONObject {
        val url = "https://${parsed.registry}/v2/${parsed.repository}/manifests/$refOrDigest"
        val (regHost, _) = registryHostAndPort(parsed.registry)
        var res = openHttpsWithAuth(url, regHost, tokenHolder.firstOrNull(), ACCEPT_MANIFESTS, null, connectTimeoutMs)
        if (res.conn.responseCode == 401) {
            if (!res.sameOrigin) {
                val redirHost = res.conn.url.host
                res.conn.disconnect()
                throw SecurityException("CVE-2020-15157 guard: refusing 401 auth challenge from cross-origin redirect host '$redirHost'")
            }
            val wwwAuth = res.conn.getHeaderField("WWW-Authenticate")
                ?: res.conn.getHeaderField("www-authenticate")
                ?: ""
            res.conn.disconnect()
            res = when {
                wwwAuth.startsWith("Bearer ", ignoreCase = true) -> {
                    val newTok = fetchBearerToken(wwwAuth, regHost, basicCreds, connectTimeoutMs)
                    tokenHolder.clear()
                    tokenHolder.add(newTok)
                    openHttpsWithAuth(url, regHost, newTok, ACCEPT_MANIFESTS, null, connectTimeoutMs)
                }
                wwwAuth.startsWith("Basic ", ignoreCase = true) && basicCreds != null -> {
                    openHttpsWithAuth(url, regHost, null, ACCEPT_MANIFESTS, basicCreds, connectTimeoutMs)
                }
                else -> throw IllegalStateException(
                    if (basicCreds == null && wwwAuth.startsWith("Basic ", ignoreCase = true))
                        "Registry '${parsed.registry}' requires login (add credentials in Mirrors & Logins)"
                    else "Registry requires unsupported auth scheme: $wwwAuth"
                )
            }
        }
        val conn = res.conn
        try {
            if (conn.responseCode !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.use { readBoundedUtf8(it, 4096) }?.take(200)
                }.getOrNull().orEmpty()
                throw IllegalStateException("Manifest fetch failed (HTTP ${conn.responseCode}): $errBody")
            }
            val text = conn.inputStream.use { readBoundedUtf8(it) }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256File(file: File): String {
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

    private fun downloadVerifiedBlob(
        parsed: ParsedOciRef,
        digest: String,
        tokenHolder: MutableList<String?>,
        basicCreds: Pair<String, String>?,
        connectTimeoutMs: Int,
        label: String,
        onProgress: (String) -> Unit,
    ): File {
        val hex = normalizeSha256(digest)
        val outFile = File(vault.ociBlobsDir, hex)
        if (outFile.exists() && outFile.length() > 0L) {
            if (sha256File(outFile).equals(hex, ignoreCase = true)) {
                onProgress("Cache hit for $label (${hex.take(12)})")
                return outFile
            }
            outFile.delete()
        }

        if (vault.ociBlobsDir.usableSpace < MIN_FREE_SPACE_BYTES) {
            throw IllegalStateException("Insufficient free space on /data for OCI blob cache (< 512 MiB)")
        }

        val url = "https://${parsed.registry}/v2/${parsed.repository}/blobs/sha256:$hex"
        val (regHost, _) = registryHostAndPort(parsed.registry)
        var res = openHttpsWithAuth(url, regHost, tokenHolder.firstOrNull(), null, null, connectTimeoutMs)
        if (res.conn.responseCode == 401) {
            if (!res.sameOrigin) {
                val redirHost = res.conn.url.host
                res.conn.disconnect()
                throw SecurityException("CVE-2020-15157 guard: refusing 401 auth challenge from cross-origin blob redirect host '$redirHost'")
            }
            val wwwAuth = res.conn.getHeaderField("WWW-Authenticate")
                ?: res.conn.getHeaderField("www-authenticate")
                ?: ""
            res.conn.disconnect()
            res = when {
                wwwAuth.startsWith("Bearer ", ignoreCase = true) -> {
                    val newTok = fetchBearerToken(wwwAuth, regHost, basicCreds, connectTimeoutMs)
                    tokenHolder.clear()
                    tokenHolder.add(newTok)
                    openHttpsWithAuth(url, regHost, newTok, null, null, connectTimeoutMs)
                }
                wwwAuth.startsWith("Basic ", ignoreCase = true) && basicCreds != null -> {
                    openHttpsWithAuth(url, regHost, null, null, basicCreds, connectTimeoutMs)
                }
                else -> throw IllegalStateException("Registry requires unsupported auth scheme for blob: $wwwAuth")
            }
        }
        val conn = res.conn

        val tmpFile = File(vault.ociBlobsDir, "$hex.part")
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Blob download failed for $label: HTTP ${conn.responseCode}")
            }
            val totalLen = conn.contentLengthLong
            if (totalLen > MAX_ARCHIVE_IMPORT_BYTES) {
                throw IllegalStateException("OCI blob $label exceeds 2 GiB safety cap")
            }
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var got = 0L
            var lastSpaceCheck = 0L
            var lastUiMs = 0L
            conn.inputStream.use { inp ->
                tmpFile.outputStream().use { out ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > MAX_ARCHIVE_IMPORT_BYTES) {
                            throw IllegalStateException("OCI blob $label exceeded 2 GiB safety cap during stream")
                        }
                        if (got - lastSpaceCheck >= SPACE_CHECK_INTERVAL_BYTES) {
                            lastSpaceCheck = got
                            if (vault.ociBlobsDir.usableSpace < MIN_FREE_SPACE_BYTES) {
                                throw IllegalStateException("Aborted OCI pull: /data free space dropped below 512 MiB")
                            }
                        }
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 350L) {
                            lastUiMs = now
                            val mb = got / (1024.0 * 1024.0)
                            if (totalLen > 0L) {
                                val pct = ((got * 100L) / totalLen).coerceIn(0, 100)
                                onProgress(
                                    String.format(
                                        java.util.Locale.US,
                                        "Pulling %s: %d%% (%.1f MB)",
                                        label,
                                        pct,
                                        mb
                                    )
                                )
                            } else {
                                onProgress(String.format(java.util.Locale.US, "Pulling %s: %.1f MB", label, mb))
                            }
                        }
                    }
                }
            }
            val actualHex = md.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(hex, ignoreCase = true)) {
                tmpFile.delete()
                throw SecurityException("OCI blob SHA-256 mismatch for $label (expected=$hex, got=$actualHex)")
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            return outFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            if (arr.isNull(i)) null else arr.optString(i)
        }
    }

    private fun parseExposedPorts(cfgObj: JSONObject?): List<Int> {
        val ep = cfgObj?.optJSONObject("ExposedPorts") ?: return emptyList()
        val out = mutableListOf<Int>()
        val keys = ep.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val portNum = k.substringBefore('/').toIntOrNull()
            if (portNum != null && portNum in 1..65535) {
                out.add(portNum)
            }
        }
        return out.sorted().distinct()
    }

    private fun validateConfigOsArch(configRoot: JSONObject, targetArch: String, label: String): String {
        val imgOs = configRoot.optString("os", "").lowercase()
        val imgArch = configRoot.optString("architecture", "").lowercase()
        if (imgOs != "linux") {
            throw IllegalStateException("Unsupported OCI OS '${imgOs.ifEmpty { "unknown" }}' for '$label' (expected linux)")
        }
        if (imgArch != targetArch) {
            throw IllegalStateException(
                "Architecture mismatch for '$label': image is linux/${imgArch.ifEmpty { "unknown" }}, device requires linux/$targetArch"
            )
        }
        return imgArch
    }

    /**
     * Pull an OCI / Docker v2 image over HTTPS into the deduplicated `vault/oci_cache/` store.
     * Supports:
     * 1. Ordered HTTPS Docker Hub Registry Mirrors (8s connect timeout failover, canonical name preserved,
     *    NEVER receives private registry credentials).
     * 2. Hardware Keystore private registry credentials scoped strictly to `(host, effectivePort)` with
     *    CVE-2020-15157 redirect & auth-realm SSRF protection.
     */
    fun pullImage(rawRef: String, onProgress: (String) -> Unit): OciImageRecord {
        val parsed = parseImageRef(rawRef)
        val targetArch = ociArch()
        val (origHost, origPort) = registryHostAndPort(parsed.registry)
        val directCreds = secretStore?.getRegistryCredential(origHost, origPort)

        data class PullEndpoint(
            val registry: String,
            val creds: Pair<String, String>?,
            val connectTimeoutMs: Int,
            val label: String,
        )

        val mirrors = if (parsed.registry == "registry-1.docker.io" && directCreds == null) {
            vault.listOciMirrors()
        } else {
            emptyList()
        }
        val endpoints = buildList {
            for (m in mirrors) {
                // Mirrors NEVER receive Basic credentials!
                add(PullEndpoint(m, null, 8_000, "mirror $m"))
            }
            add(PullEndpoint(parsed.registry, directCreds, 20_000, parsed.registry))
        }

        var lastError: Throwable? = null
        for ((idx, ep) in endpoints.withIndex()) {
            try {
                val effRef = parsed.copy(registry = ep.registry)
                return pullImageFromEndpoint(
                    canonicalRef = parsed.canonicalName,
                    effRef = effRef,
                    targetArch = targetArch,
                    basicCreds = ep.creds,
                    connectTimeoutMs = ep.connectTimeoutMs,
                    endpointLabel = ep.label,
                    onProgress = onProgress,
                )
            } catch (t: Throwable) {
                lastError = t
                if (idx < endpoints.lastIndex) {
                    onProgress("${ep.label} failed (${t.message?.take(60)}), trying next endpoint...")
                }
            }
        }
        throw lastError ?: IllegalStateException("OCI pull failed for ${parsed.canonicalName}")
    }

    private fun pullImageFromEndpoint(
        canonicalRef: String,
        effRef: ParsedOciRef,
        targetArch: String,
        basicCreds: Pair<String, String>?,
        connectTimeoutMs: Int,
        endpointLabel: String,
        onProgress: (String) -> Unit,
    ): OciImageRecord {
        val tokenHolder = mutableListOf<String?>(null)

        onProgress("Resolving $canonicalRef ($targetArch) via $endpointLabel...")
        var manifest = fetchManifestJson(effRef, effRef.reference, tokenHolder, basicCreds, connectTimeoutMs)

        // Handle Multi-Arch Image Index / Docker Manifest List
        if (manifest.has("manifests")) {
            val list = manifest.getJSONArray("manifests")
            var chosenDigest: String? = null
            for (i in 0 until list.length()) {
                val m = list.getJSONObject(i)
                val plat = m.optJSONObject("platform") ?: continue
                val os = plat.optString("os", "")
                val arch = plat.optString("architecture", "")
                val variant = plat.optString("variant", "")
                if (os == "linux" && arch == targetArch) {
                    if (targetArch != "arm64" || variant.isEmpty() || variant == "v8") {
                        chosenDigest = m.getString("digest")
                        break
                    }
                    if (chosenDigest == null) {
                        chosenDigest = m.getString("digest")
                    }
                }
            }
            val digest = chosenDigest
                ?: throw IllegalStateException("Image '$canonicalRef' has no linux/$targetArch manifest")
            onProgress("Selected linux/$targetArch manifest (${digest.take(19)})...")
            manifest = fetchManifestJson(effRef, digest, tokenHolder, basicCreds, connectTimeoutMs)
        }

        val configDigest = manifest.getJSONObject("config").getString("digest")
        val configFile = downloadVerifiedBlob(
            effRef,
            configDigest,
            tokenHolder,
            basicCreds,
            connectTimeoutMs,
            "config",
            onProgress,
        )
        if (configFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalStateException("OCI config blob exceeds 4 MiB safety cap")
        }
        val configRoot = JSONObject(configFile.readText(Charsets.UTF_8))
        val verifiedArch = validateConfigOsArch(configRoot, targetArch, canonicalRef)
        val cfgObj = configRoot.optJSONObject("config")

        val layersArr = manifest.getJSONArray("layers")
        if (layersArr.length() == 0) {
            throw IllegalStateException("OCI manifest contains 0 layers")
        }
        val layerDigests = mutableListOf<String>()
        var totalBytes = configFile.length()
        for (i in 0 until layersArr.length()) {
            val lObj = layersArr.getJSONObject(i)
            val lDigest = lObj.getString("digest")
            val blob = downloadVerifiedBlob(
                effRef,
                lDigest,
                tokenHolder,
                basicCreds,
                connectTimeoutMs,
                "layer ${i + 1}/${layersArr.length()}",
                onProgress,
            )
            layerDigests.add("sha256:${normalizeSha256(lDigest)}")
            totalBytes += blob.length()
        }

        val record = OciImageRecord(
            id = "img_${System.currentTimeMillis()}_${normalizeSha256(configDigest).take(8)}",
            reference = canonicalRef,
            arch = verifiedArch,
            configDigest = "sha256:${normalizeSha256(configDigest)}",
            layerDigests = layerDigests,
            entrypoint = jsonStringList(cfgObj?.optJSONArray("Entrypoint")),
            cmd = jsonStringList(cfgObj?.optJSONArray("Cmd")),
            env = jsonStringList(cfgObj?.optJSONArray("Env")),
            workingDir = cfgObj?.optString("WorkingDir", "").orEmpty(),
            user = cfgObj?.optString("User", "").orEmpty(),
            exposedPorts = parseExposedPorts(cfgObj),
            totalBytes = totalBytes,
            healthcheck = parseOciConfigHealthcheck(cfgObj),
        )
        vault.saveOrReplaceOciImage(record)
        onProgress("Pulled ${record.reference} (${layerDigests.size} layers, ${totalBytes / (1024 * 1024)} MB cached)")
        return record
    }

    /**
     * Import an offline `docker save` (`manifest.json`) or `oci-archive` (`index.json`) tarball via Android SAF
     * into `vault/oci_cache/blobs/sha256/` with strict tar-slip & size guards.
     */
    fun importArchiveTar(
        input: InputStream,
        nameHint: String,
        onProgress: (String) -> Unit,
    ): OciImageRecord {
        if (vault.ociBlobsDir.usableSpace < MIN_FREE_SPACE_BYTES) {
            throw IllegalStateException("Insufficient free space on /data for OCI archive import (< 512 MiB)")
        }
        val stageDir = File(vault.ociCacheRoot, "tmp_import_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            onProgress("Unpacking OCI / docker-save archive via SAF...")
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
            extractMinimalTar(tarStream, stageDir)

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
            onProgress("Imported OCI archive '${record.reference}' (${record.layerDigests.size} layers)")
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
        val actualHex = sha256File(src)
        if (expectedHex != null && !actualHex.equals(expectedHex, ignoreCase = true)) {
            throw SecurityException("Archive blob SHA-256 mismatch (expected=$expectedHex, got=$actualHex)")
        }
        val dst = File(vault.ociBlobsDir, actualHex)
        if (!dst.exists() || dst.length() != src.length()) {
            // Same-filesystem atomic move eliminates 2x disk usage spike during archive import!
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

    private fun safeResolveChild(root: File, rel: String): File {
        val clean = rel.trimStart('/')
        if (clean.isEmpty() || clean.contains("..")) {
            throw SecurityException("Archive path traversal rejected: $rel")
        }
        val rootCanon = root.canonicalFile
        val cand = File(rootCanon, clean).canonicalFile
        if (!cand.path.startsWith(rootCanon.path + File.separator)) {
            throw SecurityException("Archive path escaped staging root: $rel")
        }
        return cand
    }

    private fun importDockerSaveDir(
        stageDir: File,
        manifestFile: File,
        nameHint: String,
        onProgress: (String) -> Unit,
    ): OciImageRecord {
        if (manifestFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("docker save manifest.json exceeds 4 MiB safety cap")
        }
        val arr = JSONArray(manifestFile.readText(Charsets.UTF_8))
        if (arr.length() == 0) throw IllegalArgumentException("Empty docker save manifest.json")
        val item = arr.getJSONObject(0)
        val repoTag = item.optJSONArray("RepoTags")?.optString(0)?.takeIf { it.isNotBlank() }
            ?: nameHint.substringBeforeLast('.').ifBlank { "imported-oci:latest" }
        val cfgFile = safeResolveChild(stageDir, item.getString("Config"))
        if (cfgFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("docker save config JSON exceeds 4 MiB safety cap")
        }
        val cfgRoot = JSONObject(cfgFile.readText(Charsets.UTF_8))
        val verifiedArch = validateConfigOsArch(cfgRoot, ociArch(), repoTag)
        val cfgObj = cfgRoot.optJSONObject("config")
        val ingestedByCanon = HashMap<String, Pair<String, Long>>()
        val (cfgDigest, cfgSize) = ingestFileAsBlob(cfgFile, null, ingestedByCanon)

        val layersArr = item.getJSONArray("Layers")
        val layerDigests = mutableListOf<String>()
        var totalBytes = cfgSize
        for (i in 0 until layersArr.length()) {
            val relLayer = layersArr.getString(i)
            onProgress("Verifying docker-save layer ${i + 1}/${layersArr.length()}...")
            val lf = safeResolveChild(stageDir, relLayer)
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
            entrypoint = jsonStringList(cfgObj?.optJSONArray("Entrypoint")),
            cmd = jsonStringList(cfgObj?.optJSONArray("Cmd")),
            env = jsonStringList(cfgObj?.optJSONArray("Env")),
            workingDir = cfgObj?.optString("WorkingDir", "").orEmpty(),
            user = cfgObj?.optString("User", "").orEmpty(),
            exposedPorts = parseExposedPorts(cfgObj),
            totalBytes = totalBytes,
            healthcheck = parseOciConfigHealthcheck(cfgObj),
        )
    }

    private fun importOciArchiveDir(
        stageDir: File,
        indexFile: File,
        nameHint: String,
        onProgress: (String) -> Unit,
    ): OciImageRecord {
        if (indexFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive index.json exceeds 4 MiB safety cap")
        }
        val idx = JSONObject(indexFile.readText(Charsets.UTF_8))
        val manifests = idx.getJSONArray("manifests")
        if (manifests.length() == 0) throw IllegalArgumentException("Empty oci-archive index.json")
        val targetArch = ociArch()

        // Prefer matching linux/<targetArch> descriptor if index.json lists multiple platforms directly
        var first = manifests.getJSONObject(0)
        for (i in 0 until manifests.length()) {
            val m = manifests.getJSONObject(i)
            val plat = m.optJSONObject("platform") ?: continue
            if (plat.optString("os", "") == "linux" && plat.optString("architecture", "") == targetArch) {
                first = m
                break
            }
        }
        val refName = first.optJSONObject("annotations")?.optString("org.opencontainers.image.ref.name")
            ?.takeIf { it.isNotBlank() }
            ?: nameHint.substringBeforeLast('.').ifBlank { "oci-archive:latest" }
        val manifestHex = normalizeSha256(first.getString("digest"))
        val topManifestFile = safeResolveChild(stageDir, "blobs/sha256/$manifestHex")
        if (topManifestFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive manifest exceeds 4 MiB safety cap")
        }
        var manifestJson = JSONObject(topManifestFile.readText(Charsets.UTF_8))
        if (manifestJson.has("manifests")) {
            val sub = manifestJson.getJSONArray("manifests")
            var pickHex: String? = null
            for (i in 0 until sub.length()) {
                val m = sub.getJSONObject(i)
                val plat = m.optJSONObject("platform") ?: continue
                val os = plat.optString("os", "")
                val arch = plat.optString("architecture", "")
                val variant = plat.optString("variant", "")
                if (os == "linux" && arch == targetArch) {
                    if (targetArch != "arm64" || variant.isEmpty() || variant == "v8") {
                        pickHex = normalizeSha256(m.getString("digest"))
                        break
                    }
                    if (pickHex == null) {
                        pickHex = normalizeSha256(m.getString("digest"))
                    }
                }
            }
            val chosenHex = pickHex
                ?: throw IllegalStateException("OCI archive '$refName' contains no linux/$targetArch manifest")
            val subFile = safeResolveChild(stageDir, "blobs/sha256/$chosenHex")
            if (subFile.length() > MAX_JSON_RESPONSE_BYTES) {
                throw IllegalArgumentException("oci-archive sub-manifest exceeds 4 MiB safety cap")
            }
            manifestJson = JSONObject(subFile.readText(Charsets.UTF_8))
        }

        val cfgHex = normalizeSha256(manifestJson.getJSONObject("config").getString("digest"))
        val cfgFile = safeResolveChild(stageDir, "blobs/sha256/$cfgHex")
        if (cfgFile.length() > MAX_JSON_RESPONSE_BYTES) {
            throw IllegalArgumentException("oci-archive config JSON exceeds 4 MiB safety cap")
        }
        val cfgRoot = JSONObject(cfgFile.readText(Charsets.UTF_8))
        val verifiedArch = validateConfigOsArch(cfgRoot, targetArch, refName)
        val cfgObj = cfgRoot.optJSONObject("config")
        val ingestedByCanon = HashMap<String, Pair<String, Long>>()
        val (cfgDigest, cfgSize) = ingestFileAsBlob(cfgFile, cfgHex, ingestedByCanon)

        val layersArr = manifestJson.getJSONArray("layers")
        val layerDigests = mutableListOf<String>()
        var totalBytes = cfgSize
        for (i in 0 until layersArr.length()) {
            val lHex = normalizeSha256(layersArr.getJSONObject(i).getString("digest"))
            onProgress("Verifying oci-archive layer ${i + 1}/${layersArr.length()}...")
            val lf = safeResolveChild(stageDir, "blobs/sha256/$lHex")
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
            entrypoint = jsonStringList(cfgObj?.optJSONArray("Entrypoint")),
            cmd = jsonStringList(cfgObj?.optJSONArray("Cmd")),
            env = jsonStringList(cfgObj?.optJSONArray("Env")),
            workingDir = cfgObj?.optString("WorkingDir", "").orEmpty(),
            user = cfgObj?.optString("User", "").orEmpty(),
            exposedPorts = parseExposedPorts(cfgObj),
            totalBytes = totalBytes,
            healthcheck = parseOciConfigHealthcheck(cfgObj),
        )
    }

    /**
     * Minimal, zero-dependency streaming POSIX/USTAR/GNU-LongName/PAX tar reader for outer
     * `docker save` / `oci-archive` bundles (ignores symlinks/devices; strictly confines paths
     * and supports regular-file hardlinks within `destRoot` for multi-layer docker saves).
     */
    private fun extractMinimalTar(inp: InputStream, destRoot: File) {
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

        while (readFully(hdr, 512)) {
            if (hdr.all { it.toInt() == 0 }) break
            entries++
            if (entries > MAX_ARCHIVE_ENTRIES) {
                throw IllegalArgumentException("Archive exceeds max $MAX_ARCHIVE_ENTRIES entries")
            }
            val typeFlag = hdr[156].toInt().toChar()
            val headerSize = parseOctal(hdr, 124, 12)
            if (headerSize < 0 || headerSize > MAX_ARCHIVE_IMPORT_BYTES) {
                throw IllegalArgumentException("Invalid archive entry size: $headerSize")
            }

            if (typeFlag == 'L') {
                // GNU LongName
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
                // Per-entry PAX extended header: extract `path=`, `size=`, `linkpath=`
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
            if (size < 0 || size > MAX_ARCHIVE_IMPORT_BYTES) {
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

            if (typeFlag == '1') {
                // Confined hardlink to an already-extracted regular file (used by older docker save deduplication)
                val cleanRel = rawName.trimStart('/').removePrefix("./")
                val cleanLink = rawLink.trimStart('/').removePrefix("./")
                if (cleanRel.isEmpty() || cleanRel.split('/').any { it == ".." } ||
                    cleanLink.isEmpty() || cleanLink.split('/').any { it == ".." }
                ) {
                    throw SecurityException("Tar-slip rejected in hardlink entry: $rawName -> $rawLink")
                }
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
                        android.system.Os.link(targetFile.path, outFile.path)
                    }.onFailure {
                        targetFile.copyTo(outFile, overwrite = true)
                    }
                }
                skipFully(size + pad)
                continue
            }

            val isRegular = (typeFlag == '0' || typeFlag == '\u0000')
            if (!isRegular) {
                skipFully(size + pad)
                continue
            }

            val cleanRel = rawName.trimStart('/').removePrefix("./")
            if (cleanRel.isEmpty() || cleanRel.split('/').any { it == ".." }) {
                throw SecurityException("Tar-slip rejected in archive: $rawName")
            }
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
                    if (totalBytes > MAX_ARCHIVE_IMPORT_BYTES) {
                        throw IllegalArgumentException("Archive exceeded 2 GiB safety limit")
                    }
                    if (totalBytes - lastSpaceCheck >= SPACE_CHECK_INTERVAL_BYTES) {
                        lastSpaceCheck = totalBytes
                        if (vault.ociBlobsDir.usableSpace < MIN_FREE_SPACE_BYTES) {
                            throw IllegalStateException("Aborted archive import: /data free space dropped below 512 MiB")
                        }
                    }
                }
            }
            skipFully(pad)
        }
    }
}
