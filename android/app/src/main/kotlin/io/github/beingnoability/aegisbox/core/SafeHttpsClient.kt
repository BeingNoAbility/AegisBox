package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale

data class SafeHttpResponse(
    val connection: HttpURLConnection,
    val finalUrl: String,
    val responseCode: Int,
    val contentType: String,
    val contentLength: Long,
)

/**
 * Shared anti-SSRF HTTPS transport for [DistroDownloader] and [DistroMirrorSpeedTester].
 *
 * Security invariants:
 * - Disables automatic `HttpURLConnection` redirects and validates every redirect hop (max 5).
 * - Rejects `userInfo`, HTTP downgrade from HTTPS, `localhost`/`*.localhost`/`*.local`, loopback,
 *   link-local (`169.254.0.0/16`), multicast, AegisBox TUN subnet (`10.88.0.0/24`), and live host
 *   `NetworkInterface` IPs via [LocalNetworkGuard].
 * - Blocks private RFC1918/CGNAT/ULA IPs on all built-in endpoints AND all cross-host redirects;
 *   only allows private IPs on the initial host when [allowPrivateInitialHost] is true (user-entered
 *   LAN/campus custom mirror).
 * - Optionally rejects `text/html*` responses so SPA fallback 200 pages and captive portals never
 *   masquerade as mirror indexes or fast speed-test hits.
 */
object SafeHttpsClient {
    const val MAX_REDIRECTS = 5
    const val MAX_INDEX_JSON_BYTES = 8 * 1024 * 1024 // 8 MiB hard cap for SimpleStreams images.json
    val DEFAULT_USER_AGENT: String = "AegisBox/${BuildConfig.VERSION_NAME}"

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    fun isHtmlContentType(rawContentType: String?): Boolean {
        val ct = rawContentType?.trim()?.lowercase(Locale.US).orEmpty()
        return ct.startsWith("text/html") || ct.startsWith("application/xhtml+xml") || ct.contains("text/html")
    }

    /**
     * Validate a single URL hop's scheme, host, and resolved DNS addresses against anti-SSRF rules.
     */
    fun validateHopUrl(
        urlStr: String,
        initialHost: String,
        hadHttps: Boolean,
        allowPrivateInitialHost: Boolean,
        allowHttpForExactHost: String?,
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
        allowedHosts: Set<String>? = null,
    ): URI {
        val uri = try {
            URI(urlStr)
        } catch (e: Exception) {
            throw SecurityException("Malformed URL rejected: ${e.message}")
        }
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val rawHost = uri.host?.trim()?.lowercase(Locale.US).orEmpty()
        val cleanHost = rawHost.trim('[', ']')
        if (cleanHost.isEmpty()) {
            throw SecurityException("Missing host in URL: $urlStr")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            throw SecurityException("Embedded credentials in URL rejected")
        }

        val httpExplicitlyAllowed = allowHttpForExactHost != null &&
            !hadHttps &&
            scheme == "http" &&
            run {
                val allowed = allowHttpForExactHost.trim().lowercase(Locale.US)
                cleanHost == allowed || cleanHost.endsWith(".$allowed")
            }

        if (scheme != "https" && !httpExplicitlyAllowed) {
            throw SecurityException(
                if (hadHttps && scheme == "http") {
                    "HTTPS-to-HTTP redirect downgrade refused for $cleanHost"
                } else {
                    "Only HTTPS URLs are allowed (got '$scheme' for $cleanHost)"
                }
            )
        }

        if (cleanHost == "localhost" || cleanHost.endsWith(".localhost") || cleanHost.endsWith(".local")) {
            throw SecurityException("Local hostname rejected: $cleanHost")
        }

        if (allowedHosts != null) {
            val normalizedAllowed = allowedHosts.mapTo(HashSet(allowedHosts.size)) {
                it.trim().lowercase(Locale.US).trim('[', ']')
            }
            if (cleanHost !in normalizedAllowed) {
                throw SecurityException("Host '$cleanHost' is not in allowed host list")
            }
        }

        val isSameAsInitial = cleanHost.equals(initialHost.trim().lowercase(Locale.US).trim('[', ']'), ignoreCase = true)
        val blockPrivate = !(allowPrivateInitialHost && isSameAsInitial)
        val addrs = resolver(cleanHost)
            ?: throw IOException("DNS lookup failed for $cleanHost")
        if (addrs.isEmpty()) {
            throw IOException("DNS returned no addresses for $cleanHost")
        }
        for (addr in addrs) {
            if (LocalNetworkGuard.isDisallowedAddress(
                    addr = addr,
                    blockPrivate = blockPrivate,
                    blockAegisTunSubnet = true,
                    checkLocalInterfaces = true,
                    localIpsOverride = localIpsOverride,
                )
            ) {
                throw SecurityException("Blocked disallowed address for $cleanHost (${addr.hostAddress})")
            }
        }
        return uri
    }

    fun openVerifiedConnection(
        urlStr: String,
        method: String = "GET",
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
        rangeHeader: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        allowPrivateInitialHost: Boolean = false,
        allowHttpForExactHost: String? = null,
        rejectHtmlContentType: Boolean = true,
        userAgent: String = DEFAULT_USER_AGENT,
        resolver: (String) -> Array<InetAddress>? = { h ->
            runCatching { InetAddress.getAllByName(h) }.getOrNull()
        },
        localIpsOverride: Set<IpBytesKey>? = null,
        connectionFactory: (URL) -> HttpURLConnection = { u -> u.openConnection() as HttpURLConnection },
        onActiveConnection: ((HttpURLConnection?) -> Unit)? = null,
        allowedHosts: Set<String>? = null,
    ): SafeHttpResponse {
        val initialUri = try {
            URI(urlStr)
        } catch (e: Exception) {
            throw SecurityException("Invalid URL: ${e.message}")
        }
        val initialHost = initialUri.host?.trim()?.lowercase(Locale.US)?.trim('[', ']').orEmpty()
        if (initialHost.isEmpty()) {
            throw SecurityException("Missing host in URL: $urlStr")
        }

        var currentUrl = urlStr
        var hadHttps = initialUri.scheme.equals("https", ignoreCase = true)

        for (hop in 0..MAX_REDIRECTS) {
            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException("Request cancelled")
            }
            val validated = validateHopUrl(
                urlStr = currentUrl,
                initialHost = initialHost,
                hadHttps = hadHttps,
                allowPrivateInitialHost = allowPrivateInitialHost,
                allowHttpForExactHost = allowHttpForExactHost,
                resolver = resolver,
                localIpsOverride = localIpsOverride,
                allowedHosts = allowedHosts,
            )
            if (validated.scheme.equals("https", ignoreCase = true)) {
                hadHttps = true
            }

            val conn = connectionFactory(validated.toURL()).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Cache-Control", "no-cache")
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
            }
            onActiveConnection?.invoke(conn)

            val code = try {
                conn.responseCode
            } catch (t: Throwable) {
                runCatching { conn.disconnect() }
                onActiveConnection?.invoke(null)
                throw t
            }

            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                runCatching { conn.disconnect() }
                onActiveConnection?.invoke(null)
                if (loc.isEmpty()) {
                    throw IOException("HTTP $code redirect missing Location header from $currentUrl")
                }
                if (hop >= MAX_REDIRECTS) {
                    throw IOException("Too many redirects (> $MAX_REDIRECTS) starting from $urlStr")
                }
                currentUrl = validated.resolve(loc).toString()
                continue
            }

            val contentType = conn.contentType.orEmpty()
            if (code in 200..299 && rejectHtmlContentType && isHtmlContentType(contentType)) {
                runCatching { conn.disconnect() }
                onActiveConnection?.invoke(null)
                throw IOException("Rejected HTML response ($contentType) from $currentUrl")
            }

            return SafeHttpResponse(
                connection = conn,
                finalUrl = currentUrl,
                responseCode = code,
                contentType = contentType,
                contentLength = conn.contentLengthLong,
            )
        }
        throw IOException("Exceeded max redirects ($MAX_REDIRECTS) for $urlStr")
    }

    /**
     * Read UTF-8 text from an open [HttpURLConnection] with a strict byte ceiling (prevents OOM).
     */
    fun readTextBounded(conn: HttpURLConnection, maxBytes: Int = MAX_INDEX_JSON_BYTES): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        conn.inputStream.use { inp ->
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw java.io.InterruptedIOException("Read cancelled")
                }
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    val limitLabel = when {
                        maxBytes >= 1024 * 1024 -> "${maxBytes / (1024 * 1024)} MiB"
                        maxBytes >= 1024 -> "${maxBytes / 1024} KiB"
                        else -> "$maxBytes B"
                    }
                    throw IOException("Response body exceeds $limitLabel limit")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
