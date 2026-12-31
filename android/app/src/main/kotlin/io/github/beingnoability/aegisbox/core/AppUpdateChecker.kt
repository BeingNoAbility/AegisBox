package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.BuildConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL

data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int = when {
        major != other.major -> major.compareTo(other.major)
        minor != other.minor -> minor.compareTo(other.minor)
        else -> patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val SEMVER_REGEX = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")

        fun parse(raw: String): SemVer? {
            val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
            val major = m.groupValues[1].toIntOrNull() ?: return null
            val minor = m.groupValues[2].toIntOrNull() ?: return null
            val patch = m.groupValues[3].toIntOrNull() ?: return null
            return SemVer(major, minor, patch)
        }
    }
}

sealed interface UpdateCheckResult {
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult
    data class UpdateAvailable(val currentVersion: String, val latestVersion: String, val releaseUrl: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Zero-telemetry, strictly on-demand update checker against GitHub Releases.
 *
 * Sends a single `HEAD` request to [LATEST_RELEASE_URL] with `instanceFollowRedirects = false`,
 * `useCaches = false`, and ONLY the fixed header `User-Agent: AegisBox`. Validates both the
 * initial URL and `Location` header via [SafeHttpsClient.validateHopUrl] and accepts only
 * stable `vX.Y.Z` release tags on the official repository.
 */
class AppUpdateChecker(
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val resolver: (String) -> Array<InetAddress>? = { host ->
        runCatching { InetAddress.getAllByName(host) }.getOrNull()
    },
    private val localIpsOverride: Set<IpBytesKey>? = null,
    private val connectionFactory: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
) {
    companion object {
        const val LATEST_RELEASE_URL = "https://github.com/BeingNoAbility/AegisBox/releases/latest"
        const val ALLOWED_HOST = "github.com"
        const val MINIMAL_USER_AGENT = "AegisBox"
        const val CONNECT_TIMEOUT_MS = 6_000
        const val READ_TIMEOUT_MS = 6_000

        private val RELEASE_TAG_URL_REGEX = Regex(
            """^https://github\.com/BeingNoAbility/AegisBox/releases/tag/v(\d+)\.(\d+)\.(\d+)$""",
        )

        fun isTrustedReleaseUrl(url: String): Boolean =
            !url.any { it == '\r' || it == '\n' } && RELEASE_TAG_URL_REGEX.matches(url)
    }

    fun checkForUpdate(): UpdateCheckResult {
        val currentSemVer = SemVer.parse(currentVersion)
            ?: return UpdateCheckResult.Error("Invalid current version")
        val displayCurrent = currentVersion.trim().removePrefix("v")

        return try {
            val initialUri = validateGitHubHop(LATEST_RELEASE_URL)
            val conn = connectionFactory(initialUri.toURL()).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", MINIMAL_USER_AGENT)
            }

            val (code, rawLocation) = try {
                conn.responseCode to conn.getHeaderField("Location")
            } finally {
                runCatching { conn.disconnect() }
            }

            if (code != HttpURLConnection.HTTP_MOVED_TEMP) {
                return UpdateCheckResult.Error("Unexpected HTTP $code")
            }
            if (rawLocation.isNullOrBlank()) {
                return UpdateCheckResult.Error("Missing redirect location")
            }
            if (rawLocation.any { it == '\r' || it == '\n' }) {
                return UpdateCheckResult.Error("Invalid redirect location")
            }

            val location = rawLocation.trim()
            val match = RELEASE_TAG_URL_REGEX.matchEntire(location)
                ?: return UpdateCheckResult.Error("Untrusted or pre-release redirect")
            val major = match.groupValues[1].toIntOrNull()
            val minor = match.groupValues[2].toIntOrNull()
            val patch = match.groupValues[3].toIntOrNull()
            if (major == null || minor == null || patch == null) {
                return UpdateCheckResult.Error("Invalid release version")
            }

            validateGitHubHop(location)

            val latestSemVer = SemVer(major, minor, patch)
            val latestVersion = latestSemVer.toString()
            if (latestSemVer > currentSemVer) {
                UpdateCheckResult.UpdateAvailable(displayCurrent, latestVersion, location)
            } else {
                UpdateCheckResult.UpToDate(displayCurrent, latestVersion)
            }
        } catch (e: SecurityException) {
            UpdateCheckResult.Error(sanitizeError(e.message, "Security validation failed"))
        } catch (e: IOException) {
            UpdateCheckResult.Error(sanitizeError(e.message, "Network unavailable"))
        } catch (e: Exception) {
            UpdateCheckResult.Error(sanitizeError(e.message, "Unexpected error"))
        }
    }

    private fun validateGitHubHop(urlStr: String): URI = SafeHttpsClient.validateHopUrl(
        urlStr = urlStr,
        initialHost = ALLOWED_HOST,
        hadHttps = true,
        allowPrivateInitialHost = false,
        allowHttpForExactHost = null,
        resolver = resolver,
        localIpsOverride = localIpsOverride,
    )

    private fun sanitizeError(raw: String?, fallback: String): String {
        val cleaned = raw?.replace(Regex("""[\r\n\t]+"""), " ")?.trim().orEmpty()
        return if (cleaned.isEmpty()) fallback else cleaned.take(120)
    }
}
