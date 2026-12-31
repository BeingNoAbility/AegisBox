package io.github.beingnoability.aegisbox.core

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import java.util.Locale

data class SharedExchangeItem(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long? = null,
)

data class PendingShareBatch(
    val items: List<SharedExchangeItem>,
    val truncatedCount: Int = 0,
    val skippedUnsafeCount: Int = 0,
)

sealed interface IncomingShareParseResult {
    data object NotAShareIntent : IncomingShareParseResult
    data object TextOnlyUnsupported : IncomingShareParseResult
    data object AllBlockedOrEmpty : IncomingShareParseResult
    data class Ready(val batch: PendingShareBatch) : IncomingShareParseResult
}

/**
 * Hardened inbound `ACTION_SEND` / `ACTION_SEND_MULTIPLE` parser following `android-intent-security`:
 * - Strictly allowlists third-party `content://` URIs while blocking self-package and cross-flavor
 *   AegisBox authorities (including `<userId>@` userInfo spoofing).
 * - Never reads or launches nested `Intent` extras or `ClipData.Item.intent`, and never calls
 *   `takePersistableUriPermission`.
 * - Bounds batch size to [MAX_SHARED_FILES] and sanitizes/disambiguates guest filenames.
 */
object IncomingShareParser {
    const val MAX_SHARED_FILES = 16
    const val MAX_DAEMON_FILENAME_LENGTH = 120
    private const val MAX_FILENAME_LENGTH = 180
    private const val MAX_EXTENSION_LENGTH = 16
    private const val AEGIS_PKG_PREFIX = "io.github.beingnoability.aegisbox"

    private val COMPOUND_EXTENSIONS = listOf(".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst", ".tar.lz4")

    fun isAllowedShareUri(uri: Uri?, selfPackage: String): Boolean {
        if (uri == null) return false
        val raw = safeExtract { uri.toString() } ?: return false
        if (raw.isEmpty() || raw.any { it.code < 0x20 || it.code == 0x7F }) return false
        if (!uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)) return false

        val encodedAuth = safeExtract { uri.encodedAuthority }
        val decodedAuth = safeExtract { uri.authority }
        if (encodedAuth.isNullOrBlank() || decodedAuth.isNullOrBlank()) return false
        if (hasUnsafeAuthorityChars(encodedAuth) || hasUnsafeAuthorityChars(decodedAuth)) return false

        val lowerEncodedAuth = encodedAuth.lowercase(Locale.ROOT)
        if (
            lowerEncodedAuth.contains("%00") ||
            lowerEncodedAuth.contains("%2f") ||
            lowerEncodedAuth.contains("%5c") ||
            lowerEncodedAuth.contains("%3f") ||
            lowerEncodedAuth.contains("%23")
        ) return false

        val hostPart = stripUserInfo(decodedAuth).lowercase(Locale.ROOT)
        val encodedHostPart = stripUserInfo(encodedAuth).lowercase(Locale.ROOT)
        val uriHost = safeExtract { uri.host }?.lowercase(Locale.ROOT)
        if (hostPart.isBlank() || encodedHostPart.isBlank() || uriHost.isNullOrBlank()) return false
        if (hasUnsafeAuthorityChars(uriHost)) return false

        val selfLower = selfPackage.trim().lowercase(Locale.ROOT)
        val candidates = listOf(
            hostPart,
            hostPart.substringBefore(':'),
            encodedHostPart,
            encodedHostPart.substringBefore(':'),
            uriHost,
            stripUserInfo(uriHost).substringBefore(':'),
        )
        return candidates.all { candidate ->
            candidate.isNotBlank() && !isBlockedAuthorityHost(candidate, selfLower)
        }
    }

    fun sanitizeExchangeFilename(
        rawName: String?,
        fallbackPrefix: String = "shared_file",
        index: Int = 1,
    ): String {
        val safeFallback = "${fallbackPrefix.ifBlank { "shared_file" }}_${index.coerceAtLeast(1)}"
        if (rawName.isNullOrBlank()) return safeFallback

        val lastSegment = rawName.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: return safeFallback
        var cleaned = lastSegment.filter { ch -> ch.code > 0x1F && ch.code != 0x7F }.trim()
        while (cleaned.startsWith('.')) {
            cleaned = cleaned.trimStart('.').trimStart()
        }
        cleaned = cleaned.trim()
        if (cleaned.isEmpty()) return safeFallback

        if (cleaned.length <= MAX_FILENAME_LENGTH) return cleaned
        val (stem, ext) = splitStemAndExtension(cleaned)
        val maxStemLen = (MAX_FILENAME_LENGTH - ext.length).coerceAtLeast(1)
        val truncatedStem = safeTakeChars(stem, maxStemLen).trimEnd().ifEmpty { safeTakeChars(stem, maxStemLen) }
        return safeTakeChars(truncatedStem + ext, MAX_FILENAME_LENGTH).ifEmpty { safeFallback }
    }

    fun disambiguateFilenames(names: List<String>): List<String> {
        val usedLower = HashSet<String>(names.size * 2)
        val result = ArrayList<String>(names.size)
        for (name in names) {
            val baseKey = name.lowercase(Locale.ROOT)
            if (usedLower.add(baseKey)) {
                result.add(name)
                continue
            }
            val (stem, ext) = splitStemAndExtension(name)
            var suffix = 2
            while (true) {
                val tag = " ($suffix)"
                val maxStemLen = (MAX_FILENAME_LENGTH - tag.length - ext.length).coerceAtLeast(1)
                val candidate = "${safeTakeChars(stem, maxStemLen)}$tag$ext"
                if (usedLower.add(candidate.lowercase(Locale.ROOT))) {
                    result.add(candidate)
                    break
                }
                suffix++
            }
        }
        return result
    }

    /**
     * Converts any filename into a strictly ASCII `[A-Za-z0-9._-]` guest filename matching
     * `runtime/aegisd/src/container/exec.rs` (non-empty, no leading `.`, `<= 120` chars,
     * extension preserved). Human-readable UTF-8 names remain intact for UI display.
     */
    fun toDaemonExchangeFilename(
        rawName: String?,
        fallbackPrefix: String = "shared",
        index: Int = 1,
    ): String {
        val safePrefix = fallbackPrefix
            .filter { isAsciiAlnum(it) || it == '_' || it == '-' }
            .ifEmpty { "shared" }
        val fallbackStem = "${safePrefix}_${index.coerceAtLeast(1)}"
        if (rawName.isNullOrBlank()) return fallbackStem.take(MAX_DAEMON_FILENAME_LENGTH)

        val lastSegment = rawName.split('/', '\\').lastOrNull { it.isNotEmpty() }
            ?: return fallbackStem.take(MAX_DAEMON_FILENAME_LENGTH)
        var cleaned = lastSegment.filter { ch -> ch.code > 0x1F && ch.code != 0x7F }.trim()
        while (cleaned.startsWith('.')) {
            cleaned = cleaned.trimStart('.').trimStart()
        }
        cleaned = cleaned.trim()
        if (cleaned.isEmpty()) return fallbackStem.take(MAX_DAEMON_FILENAME_LENGTH)

        val (rawStem, rawExt) = splitStemAndExtension(cleaned)
        val filteredExt = rawExt.filter(::isDaemonAsciiChar)
        val validExt = if (
            filteredExt.startsWith('.') &&
            filteredExt.length <= MAX_EXTENSION_LENGTH &&
            filteredExt.drop(1).any(::isAsciiAlnum)
        ) {
            filteredExt
        } else {
            ""
        }
        val filteredStem = rawStem.filter(::isDaemonAsciiChar).trimStart('.')
        val stem = filteredStem.ifEmpty { fallbackStem }
        val maxStemLen = (MAX_DAEMON_FILENAME_LENGTH - validExt.length).coerceAtLeast(1)
        return stem.take(maxStemLen) + validExt
    }

    /**
     * Converts and deduplicates a batch of filenames case-insensitively in the post-ASCII-filter
     * daemon namespace using `_2`, `_3`, ... suffixes while preserving extensions and `<= 120` chars.
     */
    fun disambiguateDaemonFilenames(
        rawNames: List<String>,
        fallbackPrefix: String = "shared",
    ): List<String> {
        val usedLower = HashSet<String>(rawNames.size * 2)
        val result = ArrayList<String>(rawNames.size)
        for ((idx, rawName) in rawNames.withIndex()) {
            val base = toDaemonExchangeFilename(rawName, fallbackPrefix = fallbackPrefix, index = idx + 1)
            if (usedLower.add(base.lowercase(Locale.ROOT))) {
                result.add(base)
                continue
            }
            val (stem, ext) = splitStemAndExtension(base)
            var suffix = 2
            while (true) {
                val tag = "_$suffix"
                val maxStemLen = (MAX_DAEMON_FILENAME_LENGTH - tag.length - ext.length).coerceAtLeast(1)
                val candidate = "${stem.take(maxStemLen)}$tag$ext"
                if (usedLower.add(candidate.lowercase(Locale.ROOT))) {
                    result.add(candidate)
                    break
                }
                suffix++
            }
        }
        return result
    }

    private fun isDaemonAsciiChar(c: Char): Boolean =
        isAsciiAlnum(c) || c == '.' || c == '_' || c == '-'

    private fun isAsciiAlnum(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')

    fun resolveContentMetadata(contentResolver: ContentResolver, uri: Uri): Pair<String?, Long?> =
        safeExtract {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null to null
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    cursor.getLong(sizeIdx).takeIf { it >= 0L }
                } else {
                    null
                }
                name to size
            }
        } ?: (null to null)

    fun parse(intent: Intent?, context: Context): IncomingShareParseResult =
        parse(intent, context.packageName) { uri -> resolveContentMetadata(context.contentResolver, uri) }

    fun parse(
        intent: Intent?,
        selfPackage: String,
        resolveMetadata: (Uri) -> Pair<String?, Long?>,
    ): IncomingShareParseResult {
        val action = safeExtract { intent?.action }
        if (intent == null || (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE)) {
            return IncomingShareParseResult.NotAShareIntent
        }

        val rawUris = LinkedHashMap<String, Uri>()
        fun addCandidate(uri: Uri?) {
            if (uri == null) return
            val key = safeExtract { uri.toString() } ?: return
            if (key.isNotEmpty()) rawUris.putIfAbsent(key, uri)
        }

        if (action == Intent.ACTION_SEND) {
            safeExtract {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            }?.let(::addCandidate)
        } else {
            safeExtract {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            }?.forEach(::addCandidate)
        }

        val clipData = safeExtract { intent.clipData }
        if (clipData != null) {
            val count = safeExtract { clipData.itemCount } ?: 0
            for (i in 0 until count) {
                val item = safeExtract { clipData.getItemAt(i) } ?: continue
                // Never read or launch ClipData.Item.intent; inspect item.uri only.
                addCandidate(safeExtract { item.uri })
            }
        }

        if (rawUris.isEmpty()) {
            return if (hasNonBlankShareText(intent, clipData)) {
                IncomingShareParseResult.TextOnlyUnsupported
            } else {
                IncomingShareParseResult.AllBlockedOrEmpty
            }
        }

        val allowed = ArrayList<Uri>(rawUris.size)
        var skippedUnsafeCount = 0
        for (uri in rawUris.values) {
            if (isAllowedShareUri(uri, selfPackage)) allowed.add(uri) else skippedUnsafeCount++
        }
        if (allowed.isEmpty()) return IncomingShareParseResult.AllBlockedOrEmpty

        val truncatedCount = (allowed.size - MAX_SHARED_FILES).coerceAtLeast(0)
        val accepted = if (truncatedCount > 0) allowed.take(MAX_SHARED_FILES) else allowed
        val resolved = accepted.mapIndexed { idx, uri ->
            val (rawName, rawSize) = safeExtract { resolveMetadata(uri) } ?: (null to null)
            Triple(uri, sanitizeExchangeFilename(rawName, index = idx + 1), rawSize?.takeIf { it >= 0L })
        }
        val uniqueNames = disambiguateFilenames(resolved.map { it.second })
        val items = resolved.mapIndexed { idx, (uri, _, size) ->
            SharedExchangeItem(uri = uri, displayName = uniqueNames[idx], sizeBytes = size)
        }
        return IncomingShareParseResult.Ready(
            PendingShareBatch(
                items = items,
                truncatedCount = truncatedCount,
                skippedUnsafeCount = skippedUnsafeCount,
            ),
        )
    }

    private fun hasNonBlankShareText(intent: Intent, clipData: ClipData?): Boolean {
        if (!safeExtract { intent.getCharSequenceExtra(Intent.EXTRA_TEXT) }.isNullOrBlank()) return true
        if (!safeExtract { intent.getStringExtra(Intent.EXTRA_HTML_TEXT) }.isNullOrBlank()) return true
        if (clipData != null) {
            val count = safeExtract { clipData.itemCount } ?: 0
            for (i in 0 until count) {
                val item = safeExtract { clipData.getItemAt(i) } ?: continue
                if (!safeExtract { item.text }.isNullOrBlank()) return true
                if (!safeExtract { item.htmlText }.isNullOrBlank()) return true
            }
        }
        return false
    }

    private fun hasUnsafeAuthorityChars(value: String): Boolean =
        value.any { c -> c == '/' || c == '\\' || c == '?' || c == '#' || c.code < 0x20 || c.code == 0x7F || c.isWhitespace() }

    private fun stripUserInfo(authority: String): String {
        val atIdx = authority.lastIndexOf('@')
        return if (atIdx >= 0) authority.substring(atIdx + 1) else authority
    }

    private fun isBlockedAuthorityHost(hostLower: String, selfLower: String): Boolean {
        if (selfLower.isNotEmpty() && (hostLower == selfLower || hostLower.startsWith("$selfLower.") || hostLower.contains(selfLower))) {
            return true
        }
        return hostLower == AEGIS_PKG_PREFIX ||
            hostLower.startsWith("$AEGIS_PKG_PREFIX.") ||
            hostLower.contains(AEGIS_PKG_PREFIX)
    }

    private fun splitStemAndExtension(name: String): Pair<String, String> {
        val lower = name.lowercase(Locale.ROOT)
        for (compound in COMPOUND_EXTENSIONS) {
            if (lower.endsWith(compound) && name.length > compound.length) {
                return name.dropLast(compound.length) to name.takeLast(compound.length)
            }
        }
        val dot = name.lastIndexOf('.')
        if (dot > 0) {
            val ext = name.substring(dot)
            if (ext.length in 2..MAX_EXTENSION_LENGTH && ext.none(Char::isWhitespace)) {
                return name.substring(0, dot) to ext
            }
        }
        return name to ""
    }

    private fun safeTakeChars(value: String, maxLen: Int): String {
        if (value.length <= maxLen) return value
        var end = maxLen.coerceAtLeast(0)
        if (end > 0 && Character.isHighSurrogate(value[end - 1])) end--
        return value.substring(0, end)
    }

    private inline fun <T> safeExtract(block: () -> T): T? = try {
        block()
    } catch (_: BadParcelableException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
