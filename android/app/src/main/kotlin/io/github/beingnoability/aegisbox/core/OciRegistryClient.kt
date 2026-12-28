package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Unprivileged App-side OCI Distribution Spec v1.1 Registry HTTPS Puller.
 *
 * Security & Architecture Invariants:
 * 1. Runs 100% inside the unprivileged Android App process (`UID 10xxx`) so TLS, system CA roots,
 *    Private DNS, and Android `VpnService` work natively with ZERO privileged network access!
 * 2. Deduplicated content-addressed blob cache strictly under `vault/oci_cache/blobs/sha256/`.
 * 3. Every config & layer blob is streamed through SHA-256 verification before atomic rename;
 *    cross-origin redirects strip `Authorization` headers (CVE-2020-15157) and enforce HTTPS +
 *    `LocalNetworkGuard` anti-SSRF rules.
 * 4. Offline `docker save` / `oci-archive` SAF imports delegate cleanly to [OciArchiveImporter].
 */
class OciRegistryClient(
    private val vault: VaultStore,
    private val secretStore: SecretVault? = null,
) {
    companion object {
        fun parseImageRef(raw: String): ParsedOciRef = OciRefAndSecurity.parseImageRef(raw)
    }

    private val archiveImporter = OciArchiveImporter(vault)

    private fun ociArch(): String = when (vault.deviceArch()) {
        "x86_64" -> "amd64"
        else -> "arm64"
    }

    private data class HttpsOpenResult(
        val conn: HttpURLConnection,
        val sameOrigin: Boolean,
    )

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
        val origPort = OciRefAndSecurity.effectivePort(currentUrl)

        for (hop in 0..OciRefAndSecurity.MAX_REDIRECTS) {
            val sameOrigin = OciRefAndSecurity.isSameOrigin(origHost, origPort, currentUrl)
            val authHeader = OciRefAndSecurity.computeAuthorizationHeader(
                hop = hop,
                sameOrigin = sameOrigin,
                basicAuth = basicAuth,
                bearerToken = bearerToken,
            )
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "AegisBox-OCI/${BuildConfig.VERSION_NAME}")
                if (accept != null) setRequestProperty("Accept", accept)
                if (authHeader != null) setRequestProperty("Authorization", authHeader)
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
                if (LocalNetworkGuard.isDisallowedAuthRealmHost(nextUrl.host, targetRegistryHost)) {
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
        if (LocalNetworkGuard.isDisallowedAuthRealmHost(realmUrl.host, targetRegistryHost)) {
            throw SecurityException("Blocked disallowed/SSRF auth realm host: ${realmUrl.host}")
        }
        val qs = buildList {
            params["service"]?.let { add("service=${URLEncoder.encode(it, "UTF-8")}") }
            params["scope"]?.let { add("scope=${URLEncoder.encode(it, "UTF-8")}") }
        }.joinToString("&")
        val authUrl = if (qs.isEmpty()) realm else if (realm.contains('?')) "$realm&$qs" else "$realm?$qs"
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
            val body = conn.inputStream.use { OciRefAndSecurity.readBoundedUtf8(it) }
            val json = Json.parseToJsonElement(body).jsonObject
            return OciRefAndSecurity.optString(json, "token")
                .ifBlank { OciRefAndSecurity.optString(json, "access_token") }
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
    ): JsonObject {
        val url = "https://${parsed.registry}/v2/${parsed.repository}/manifests/$refOrDigest"
        val (regHost, _) = OciRefAndSecurity.registryHostAndPort(parsed.registry)
        var res = openHttpsWithAuth(
            urlStr = url,
            targetRegistryHost = regHost,
            bearerToken = tokenHolder.firstOrNull(),
            accept = OciRefAndSecurity.ACCEPT_MANIFESTS,
            basicAuth = null,
            connectTimeoutMs = connectTimeoutMs,
        )
        if (res.conn.responseCode == 401) {
            if (!res.sameOrigin) {
                val redirHost = res.conn.url.host
                res.conn.disconnect()
                throw SecurityException(
                    "CVE-2020-15157 guard: refusing 401 auth challenge from cross-origin redirect host '$redirHost'"
                )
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
                    openHttpsWithAuth(url, regHost, newTok, OciRefAndSecurity.ACCEPT_MANIFESTS, null, connectTimeoutMs)
                }
                wwwAuth.startsWith("Basic ", ignoreCase = true) && basicCreds != null -> {
                    openHttpsWithAuth(url, regHost, null, OciRefAndSecurity.ACCEPT_MANIFESTS, basicCreds, connectTimeoutMs)
                }
                else -> throw IllegalStateException(
                    if (basicCreds == null && wwwAuth.startsWith("Basic ", ignoreCase = true)) {
                        "Registry '${parsed.registry}' requires login (add credentials in Mirrors & Logins)"
                    } else {
                        "Registry requires unsupported auth scheme: $wwwAuth"
                    }
                )
            }
        }
        val conn = res.conn
        try {
            if (conn.responseCode !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.use { OciRefAndSecurity.readBoundedUtf8(it, 4096) }?.take(200)
                }.getOrNull().orEmpty()
                throw IllegalStateException("Manifest fetch failed (HTTP ${conn.responseCode}): $errBody")
            }
            val text = conn.inputStream.use { OciRefAndSecurity.readBoundedUtf8(it) }
            return Json.parseToJsonElement(text).jsonObject
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadVerifiedBlob(
        parsed: ParsedOciRef,
        digest: String,
        tokenHolder: MutableList<String?>,
        basicCreds: Pair<String, String>?,
        connectTimeoutMs: Int,
        label: String,
        layerIdx: Int?,
        layerTotal: Int?,
        onProgress: (ProgressEvent) -> Unit,
    ): File {
        val hex = OciRefAndSecurity.normalizeSha256(digest)
        val outFile = File(vault.ociBlobsDir, hex)
        if (outFile.exists() && outFile.length() > 0L) {
            if (OciRefAndSecurity.sha256File(outFile).equals(hex, ignoreCase = true)) {
                if (layerIdx != null && layerTotal != null) {
                    onProgress(ProgressEvent.LayerCacheHit(layerIdx, layerTotal))
                } else {
                    onProgress(ProgressEvent.ConfigCacheHit(hex.take(12)))
                }
                return outFile
            }
            outFile.delete()
        }

        if (vault.ociBlobsDir.usableSpace < OciRefAndSecurity.MIN_FREE_SPACE_BYTES) {
            throw IllegalStateException("Insufficient free space on /data for OCI blob cache (< 512 MiB)")
        }

        val url = "https://${parsed.registry}/v2/${parsed.repository}/blobs/sha256:$hex"
        val (regHost, _) = OciRefAndSecurity.registryHostAndPort(parsed.registry)
        var res = openHttpsWithAuth(url, regHost, tokenHolder.firstOrNull(), null, null, connectTimeoutMs)
        if (res.conn.responseCode == 401) {
            if (!res.sameOrigin) {
                val redirHost = res.conn.url.host
                res.conn.disconnect()
                throw SecurityException(
                    "CVE-2020-15157 guard: refusing 401 auth challenge from cross-origin blob redirect host '$redirHost'"
                )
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
            if (totalLen > OciRefAndSecurity.MAX_ARCHIVE_IMPORT_BYTES) {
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
                        if (Thread.currentThread().isInterrupted) {
                            throw java.io.InterruptedIOException("OCI pull cancelled")
                        }
                        val n = inp.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > OciRefAndSecurity.MAX_ARCHIVE_IMPORT_BYTES) {
                            throw IllegalStateException("OCI blob $label exceeded 2 GiB safety cap during stream")
                        }
                        if (got - lastSpaceCheck >= OciRefAndSecurity.SPACE_CHECK_INTERVAL_BYTES) {
                            lastSpaceCheck = got
                            if (vault.ociBlobsDir.usableSpace < OciRefAndSecurity.MIN_FREE_SPACE_BYTES) {
                                throw IllegalStateException("Aborted OCI pull: /data free space dropped below 512 MiB")
                            }
                        }
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 350L) {
                            lastUiMs = now
                            val mb = got / (1024.0 * 1024.0)
                            val pct = if (totalLen > 0L) ((got * 100L) / totalLen).toInt().coerceIn(0, 100) else null
                            if (layerIdx != null && layerTotal != null) {
                                onProgress(ProgressEvent.DownloadingLayer(layerIdx, layerTotal, pct, mb))
                            } else {
                                onProgress(ProgressEvent.DownloadingConfig(pct, mb))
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

    fun pullImage(rawRef: String, onProgress: (ProgressEvent) -> Unit): OciImageRecord {
        val parsed = OciRefAndSecurity.parseImageRef(rawRef)
        val targetArch = ociArch()
        val (origHost, origPort) = OciRefAndSecurity.registryHostAndPort(parsed.registry)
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
                    onProgress(ProgressEvent.EndpointFallback(ep.label, t.message?.take(60).orEmpty()))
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
        onProgress: (ProgressEvent) -> Unit,
    ): OciImageRecord {
        val tokenHolder = mutableListOf<String?>(null)

        onProgress(ProgressEvent.ResolvingImage(canonicalRef, targetArch, endpointLabel))
        var manifest = fetchManifestJson(effRef, effRef.reference, tokenHolder, basicCreds, connectTimeoutMs)

        OciRefAndSecurity.optArray(manifest, "manifests")?.let { list ->
            var chosenDigest: String? = null
            for (el in list) {
                val m = el.jsonObject
                val plat = OciRefAndSecurity.optObject(m, "platform") ?: continue
                val os = OciRefAndSecurity.optString(plat, "os")
                val arch = OciRefAndSecurity.optString(plat, "architecture")
                val variant = OciRefAndSecurity.optString(plat, "variant")
                if (os == "linux" && arch == targetArch) {
                    val dig = OciRefAndSecurity.optString(m, "digest")
                    if (targetArch != "arm64" || variant.isEmpty() || variant == "v8") {
                        chosenDigest = dig
                        break
                    }
                    if (chosenDigest == null) chosenDigest = dig
                }
            }
            val digest = chosenDigest
                ?: throw IllegalStateException("Image '$canonicalRef' has no linux/$targetArch manifest")
            onProgress(ProgressEvent.SelectedManifest(targetArch, digest.take(19)))
            manifest = fetchManifestJson(effRef, digest, tokenHolder, basicCreds, connectTimeoutMs)
        }

        val configDigest = OciRefAndSecurity.optString(OciRefAndSecurity.optObject(manifest, "config"), "digest")
        val configFile = downloadVerifiedBlob(
            effRef,
            configDigest,
            tokenHolder,
            basicCreds,
            connectTimeoutMs,
            "config",
            null,
            null,
            onProgress,
        )
        if (configFile.length() > OciRefAndSecurity.MAX_JSON_RESPONSE_BYTES) {
            throw IllegalStateException("OCI config blob exceeds 4 MiB safety cap")
        }
        val configRoot = Json.parseToJsonElement(configFile.readText(Charsets.UTF_8)).jsonObject
        val verifiedArch = OciRefAndSecurity.validateConfigOsArch(configRoot, targetArch, canonicalRef)
        val cfgObj = OciRefAndSecurity.optObject(configRoot, "config")

        val layersArr = OciRefAndSecurity.optArray(manifest, "layers")
            ?: throw IllegalStateException("OCI manifest contains 0 layers")
        if (layersArr.isEmpty()) {
            throw IllegalStateException("OCI manifest contains 0 layers")
        }
        val layerDigests = mutableListOf<String>()
        var totalBytes = configFile.length()
        for ((i, el) in layersArr.withIndex()) {
            val lDigest = OciRefAndSecurity.optString(el.jsonObject, "digest")
            val blob = downloadVerifiedBlob(
                effRef,
                lDigest,
                tokenHolder,
                basicCreds,
                connectTimeoutMs,
                "layer ${i + 1}/${layersArr.size}",
                i + 1,
                layersArr.size,
                onProgress,
            )
            layerDigests.add("sha256:${OciRefAndSecurity.normalizeSha256(lDigest)}")
            totalBytes += blob.length()
        }

        val normCfgHex = OciRefAndSecurity.normalizeSha256(configDigest)
        val record = OciImageRecord(
            id = "img_${System.currentTimeMillis()}_${normCfgHex.take(8)}",
            reference = canonicalRef,
            arch = verifiedArch,
            configDigest = "sha256:$normCfgHex",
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
        vault.saveOrReplaceOciImage(record)
        onProgress(ProgressEvent.PulledImage(record.reference, layerDigests.size, totalBytes / (1024 * 1024)))
        return record
    }

    fun importArchiveTar(
        input: InputStream,
        nameHint: String,
        onProgress: (ProgressEvent) -> Unit,
    ): OciImageRecord = archiveImporter.importArchiveTar(input, nameHint, onProgress)
}
