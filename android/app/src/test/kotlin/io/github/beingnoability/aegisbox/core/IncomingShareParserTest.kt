package io.github.beingnoability.aegisbox.core

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncomingShareParserTest {
    private val selfPkg = "io.github.beingnoability.aegisbox.debug"

    @Test
    fun actionSend_singleValidContentUri_returnsReadyWithResolvedMetadata() {
        val uri = Uri.parse("content://com.android.providers.downloads.documents/document/42")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
        }

        val result = IncomingShareParser.parse(intent, selfPkg) { "quarterly_report.pdf" to 8192L }
        assertTrue(result is IncomingShareParseResult.Ready)
        val batch = (result as IncomingShareParseResult.Ready).batch
        assertEquals(0, batch.truncatedCount)
        assertEquals(0, batch.skippedUnsafeCount)
        assertEquals(1, batch.items.size)
        assertEquals(uri, batch.items[0].uri)
        assertEquals("quarterly_report.pdf", batch.items[0].displayName)
        assertEquals(8192L, batch.items[0].sizeBytes)
    }

    @Test
    fun actionSendMultiple_truncatesBeyondMax16WithExactCount() {
        val uris = ArrayList((1..20).map { Uri.parse("content://com.example.files.provider/item/$it") })
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }

        val result = IncomingShareParser.parse(intent, selfPkg) { u ->
            "file_${u.lastPathSegment}.txt" to 128L
        }
        assertTrue(result is IncomingShareParseResult.Ready)
        val batch = (result as IncomingShareParseResult.Ready).batch
        assertEquals(IncomingShareParser.MAX_SHARED_FILES, batch.items.size)
        assertEquals(4, batch.truncatedCount)
        assertEquals(0, batch.skippedUnsafeCount)
        assertEquals("file_1.txt", batch.items.first().displayName)
        assertEquals("file_16.txt", batch.items.last().displayName)
    }

    @Test
    fun clipDataFallback_extractsUrisDeduplicatesAndIgnoresNestedIntents() {
        val uriA = Uri.parse("content://com.example.gallery/media/1")
        val uriB = Uri.parse("content://com.example.gallery/media/2")
        val nestedIntent = Intent("com.evil.HIJACK")
        val clip = ClipData.newRawUri("a", uriA).apply {
            addItem(ClipData.Item(uriB))
            addItem(ClipData.Item(nestedIntent))
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_STREAM, uriA)
            clipData = clip
        }

        val result = IncomingShareParser.parse(intent, selfPkg) { u ->
            "photo_${u.lastPathSegment}.jpg" to 2048L
        }
        assertTrue(result is IncomingShareParseResult.Ready)
        val batch = (result as IncomingShareParseResult.Ready).batch
        assertEquals(listOf(uriA, uriB), batch.items.map { it.uri })
        assertEquals(0, batch.skippedUnsafeCount)
    }

    @Test
    fun isAllowedShareUri_rejectsNonContentSchemesSelfCrossFlavorAndSpoofedAuthorities() {
        val blocked = listOf(
            null,
            Uri.parse("file:///data/user/0/$selfPkg/files/vault/instances.json"),
            Uri.parse("http://example.com/payload.bin"),
            Uri.parse("https://example.com/payload.bin"),
            Uri.parse("intent://scan/#Intent;scheme=zxing;end"),
            Uri.parse("android.resource://$selfPkg/raw/secret"),
            Uri.parse("data:text/plain;base64,SGVsbG8="),
            Uri.parse("content:///etc/passwd"),
            Uri.parse("content://$selfPkg/vault/instances.json"),
            Uri.parse("content://$selfPkg.provider/vault/instances.json"),
            Uri.parse("content://0@$selfPkg.provider/vault/instances.json"),
            Uri.parse("content://0%40$selfPkg.provider/vault/instances.json"),
            Uri.parse("content://io.github.beingnoability.aegisbox/secret"),
            Uri.parse("content://io.github.beingnoability.aegisbox.provider/secret"),
            Uri.parse("content://0@io.github.beingnoability.aegisbox.provider/secret"),
            Uri.parse("content://io.github.beingnoability.aegisbox.github.provider/secret"),
            Uri.parse("content://io.github.beingnoability.aegisbox.debug.provider/secret"),
            Uri.parse("content://io.github.beingnoability.aegisbox.github.debug.provider/secret"),
            Uri.parse("content://evil.provider/path\u0000.txt"),
            Uri.Builder().scheme("content").authority("bad\\authority").path("/a").build(),
            Uri.Builder().scheme("content").authority("bad\u0000authority").path("/a").build(),
            Uri.Builder().scheme("content").encodedAuthority("bad%2Fauthority").path("/a").build(),
        )
        for (uri in blocked) {
            assertFalse("URI must be blocked: $uri", IncomingShareParser.isAllowedShareUri(uri, selfPkg))
        }

        val allowed = listOf(
            Uri.parse("content://com.android.providers.downloads.documents/document/7"),
            Uri.parse("content://0@media/external/file/99"),
            Uri.parse("content://com.google.android.apps.docs.storage/document/abc"),
        )
        for (uri in allowed) {
            assertTrue("URI must be allowed: $uri", IncomingShareParser.isAllowedShareUri(uri, selfPkg))
        }
    }

    @Test
    fun mixedValidAndBlockedUris_reportsSkippedCountAndAllBlockedReturnsAllBlockedOrEmpty() {
        val mixed = ArrayList(
            listOf(
                Uri.parse("file:///etc/hosts"),
                Uri.parse("content://0@io.github.beingnoability.aegisbox.github.provider/x"),
                Uri.parse("content://com.example.docs/file/1"),
                Uri.parse("content://com.example.docs/file/2"),
            ),
        )
        val mixedIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, mixed)
        }
        val ready = IncomingShareParser.parse(mixedIntent, selfPkg) { "note.txt" to null }
        assertTrue(ready is IncomingShareParseResult.Ready)
        val batch = (ready as IncomingShareParseResult.Ready).batch
        assertEquals(2, batch.items.size)
        assertEquals(2, batch.skippedUnsafeCount)
        assertEquals(listOf("note.txt", "note (2).txt"), batch.items.map { it.displayName })

        val onlyBlockedIntent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///sdcard/secret.txt"))
        }
        assertEquals(
            IncomingShareParseResult.AllBlockedOrEmpty,
            IncomingShareParser.parse(onlyBlockedIntent, selfPkg) { null to null },
        )
    }

    @Test
    fun nonShareTextOnlyAndMalformedBadParcelableIntentsHandledSafely() {
        assertEquals(
            IncomingShareParseResult.NotAShareIntent,
            IncomingShareParser.parse(null, selfPkg) { null to null },
        )
        assertEquals(
            IncomingShareParseResult.NotAShareIntent,
            IncomingShareParser.parse(Intent(Intent.ACTION_VIEW), selfPkg) { null to null },
        )

        val textOnly = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "hello linux clipboard")
        }
        assertEquals(
            IncomingShareParseResult.TextOnlyUnsupported,
            IncomingShareParser.parse(textOnly, selfPkg) { null to null },
        )

        val htmlOnly = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_HTML_TEXT, "<p>snippet</p>")
        }
        assertEquals(
            IncomingShareParseResult.TextOnlyUnsupported,
            IncomingShareParser.parse(htmlOnly, selfPkg) { null to null },
        )

        val hostileIntent = object : Intent(Intent.ACTION_SEND) {
            override fun <T> getParcelableExtra(name: String?, clazz: Class<T>): T? {
                throw BadParcelableException("ClassNotFoundException when unmarshalling adversarial parcelable")
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun <T : android.os.Parcelable?> getParcelableExtra(name: String?): T? {
                throw BadParcelableException("ClassNotFoundException when unmarshalling adversarial parcelable")
            }

            override fun getCharSequenceExtra(name: String?): CharSequence? {
                throw BadParcelableException("Poisoned bundle")
            }

            override fun getStringExtra(name: String?): String? {
                throw BadParcelableException("Poisoned bundle")
            }

            override fun getClipData(): ClipData? {
                throw SecurityException("Denied clip access")
            }
        }
        assertEquals(
            IncomingShareParseResult.AllBlockedOrEmpty,
            IncomingShareParser.parse(hostileIntent, selfPkg) { null to null },
        )
    }

    @Test
    fun sanitizeExchangeFilename_neutralizesTraversalControlCharsAndPreservesExtensions() {
        assertEquals("passwd", IncomingShareParser.sanitizeExchangeFilename("../../../etc/passwd"))
        assertEquals("c.txt", IncomingShareParser.sanitizeExchangeFilename("a/b\\c.txt"))
        assertEquals("shared_file_1", IncomingShareParser.sanitizeExchangeFilename("."))
        assertEquals("shared_file_2", IncomingShareParser.sanitizeExchangeFilename("..", index = 2))
        assertEquals("shared_file_3", IncomingShareParser.sanitizeExchangeFilename(" . . . ", index = 3))
        assertEquals("shared_file_4", IncomingShareParser.sanitizeExchangeFilename(null, index = 4))
        assertEquals("hidden", IncomingShareParser.sanitizeExchangeFilename("...hidden"))
        assertEquals("clean_name.log", IncomingShareParser.sanitizeExchangeFilename("clean\u0000_\u0007name\r\n\u007f\u0085\u009b.log"))
        assertEquals("txt.exe", IncomingShareParser.sanitizeExchangeFilename("\u202etxt.exe"))
        assertEquals("safename.pdf", IncomingShareParser.sanitizeExchangeFilename("\u200esafe\u2066name\u2069\u200f.pdf"))
        assertEquals("note_中文.txt", IncomingShareParser.sanitizeExchangeFilename("note_中文.txt"))
        assertEquals("中文笔记_2026.pdf", IncomingShareParser.sanitizeExchangeFilename("目录/中文笔记_2026.pdf"))

        val longTar = "${"a".repeat(240)}.tar.gz"
        val sanitizedTar = IncomingShareParser.sanitizeExchangeFilename(longTar)
        assertEquals(180, sanitizedTar.length)
        assertTrue(sanitizedTar.endsWith(".tar.gz"))

        val longPdf = "${"b".repeat(240)}.pdf"
        val sanitizedPdf = IncomingShareParser.sanitizeExchangeFilename(longPdf)
        assertEquals(180, sanitizedPdf.length)
        assertTrue(sanitizedPdf.endsWith(".pdf"))

        val longCjk = "${"中文".repeat(50)}.txt"
        val sanitizedCjk = IncomingShareParser.sanitizeExchangeFilename(longCjk)
        assertTrue(sanitizedCjk.toByteArray(Charsets.UTF_8).size <= IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES)
        assertTrue(sanitizedCjk.endsWith(".txt"))
    }

    @Test
    fun disambiguateFilenames_deduplicatesCaseInsensitivelyPreservingExtension() {
        assertEquals(
            listOf("photo.jpg", "photo (2).jpg", "photo (3).jpg"),
            IncomingShareParser.disambiguateFilenames(listOf("photo.jpg", "photo.jpg", "photo.jpg")),
        )
        assertEquals(
            listOf("Photo.JPG", "photo (2).jpg"),
            IncomingShareParser.disambiguateFilenames(listOf("Photo.JPG", "photo.jpg")),
        )
        assertEquals(
            listOf("archive.tar.gz", "archive (2).tar.gz"),
            IncomingShareParser.disambiguateFilenames(listOf("archive.tar.gz", "archive.tar.gz")),
        )
        assertEquals(
            listOf("doc.pdf", "doc (2).pdf", "doc (3).pdf"),
            IncomingShareParser.disambiguateFilenames(listOf("doc.pdf", "doc (2).pdf", "doc.pdf")),
        )
    }

    @Test
    fun resolverSecurityExceptionOnSingleUri_fallsBackToSafeFilenameWithoutAbortingBatch() {
        val uri = Uri.parse("content://com.example.files/doc/9")
        val intent = Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uri) }
        val res = IncomingShareParser.parse(intent, selfPkg) { throw SecurityException("metadata denied") }
        assertTrue(res is IncomingShareParseResult.Ready)
        val item = (res as IncomingShareParseResult.Ready).batch.items.single()
        assertEquals("shared_file_1", item.displayName)
        assertEquals(null, item.sizeBytes)
    }

    @Test
    fun toDaemonExchangeFilename_preservesUtf8StripsBidiAndEnforces240ByteCap() {
        // Safe UTF-8 / CJK names preserved verbatim end-to-end
        assertEquals("note_中文.txt", IncomingShareParser.toDaemonExchangeFilename("note_中文.txt"))
        assertEquals("中文 笔记.pdf", IncomingShareParser.toDaemonExchangeFilename("中文 笔记.pdf"))
        assertEquals("测试文档", IncomingShareParser.toDaemonExchangeFilename("测试文档"))
        assertEquals("备份.tar.gz", IncomingShareParser.toDaemonExchangeFilename("目录/备份.tar.gz", index = 3))
        assertEquals("中文.txt", IncomingShareParser.toDaemonExchangeFilename("../evil/中文.txt"))
        assertEquals("中文 笔记.pdf", IncomingShareParser.toDaemonExchangeFilename("C:\\Users\\demo\\中文 笔记.pdf"))

        // BiDi override/isolate spoofing and C0/DEL/C1 controls stripped
        assertEquals("txt.exe", IncomingShareParser.toDaemonExchangeFilename("\u202etxt.exe"))
        assertEquals(
            "abcdef.txt",
            IncomingShareParser.toDaemonExchangeFilename(
                "\u200ea\u200fb\u202ac\u202dd\u2066e\u2069f\u0000\r\n\u007f\u0085\u009b.txt",
            ),
        )

        // Leading-dot neutralization so files are never hidden by exchange.rs or rejected as . / ..
        assertEquals("bashrc", IncomingShareParser.toDaemonExchangeFilename(".bashrc"))
        assertEquals("env", IncomingShareParser.toDaemonExchangeFilename(".env"))
        assertEquals("env", IncomingShareParser.toDaemonExchangeFilename("..env"))
        assertEquals("shared_1", IncomingShareParser.toDaemonExchangeFilename(".."))
        assertEquals("shared_1", IncomingShareParser.toDaemonExchangeFilename("."))
        assertEquals("shared_4", IncomingShareParser.toDaemonExchangeFilename("\u202e\u2066\u200f", index = 4))
        assertEquals("中文.hidden.txt", IncomingShareParser.toDaemonExchangeFilename("中文.hidden.txt"))

        // 300-byte CJK stem truncated cleanly on UTF-8 char boundary <= 240 bytes while preserving .txt
        val longCjk = IncomingShareParser.toDaemonExchangeFilename("${"中文".repeat(50)}.txt")
        val longCjkBytes = longCjk.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected <= 240 UTF-8 bytes, got $longCjkBytes", longCjkBytes <= IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES)
        assertEquals(238, longCjkBytes)
        assertTrue(longCjk.endsWith(".txt"))
        assertFalse(longCjk.startsWith("."))

        // 4-byte emoji surrogate pairs truncated at non-4-byte boundary without splitting surrogates
        val longEmoji = IncomingShareParser.toDaemonExchangeFilename("a${"\uD83D\uDE80".repeat(70)}.txt")
        assertEquals(237, longEmoji.toByteArray(Charsets.UTF_8).size)
        assertTrue(longEmoji.endsWith(".txt"))
        var eIdx = 0
        while (eIdx < longEmoji.length) {
            val ch = longEmoji[eIdx]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(
                    "Unpaired high surrogate at $eIdx",
                    eIdx + 1 < longEmoji.length && Character.isLowSurrogate(longEmoji[eIdx + 1]),
                )
                eIdx += 2
            } else {
                assertFalse("Unpaired low surrogate at $eIdx", Character.isLowSurrogate(ch))
                eIdx++
            }
        }

        val longTar = IncomingShareParser.toDaemonExchangeFilename("${"a".repeat(260)}.tar.gz")
        assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES, longTar.toByteArray(Charsets.UTF_8).size)
        assertTrue(longTar.endsWith(".tar.gz"))
        assertFalse(longTar.startsWith("."))

        val longPdf = IncomingShareParser.toDaemonExchangeFilename("${"b".repeat(260)}.pdf")
        assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES, longPdf.toByteArray(Charsets.UTF_8).size)
        assertTrue(longPdf.endsWith(".pdf"))
        assertFalse(longPdf.startsWith("."))
    }

    @Test
    fun disambiguateDaemonFilenames_deduplicatesUtf8CaseInsensitivelyWithin240Bytes() {
        assertEquals(
            listOf("note_中文.txt"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("note_中文.txt")),
        )
        assertEquals(
            listOf("中文笔记.pdf", "实验报告.pdf"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("中文笔记.pdf", "实验报告.pdf")),
        )
        assertEquals(
            listOf("中文 笔记.pdf", "中文 笔记_2.pdf", "中文 笔记_3.pdf"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("中文 笔记.pdf", "中文 笔记.pdf", "中文 笔记.pdf")),
        )
        assertEquals(
            listOf("Note_中文.TXT", "note_中文_2.txt"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("Note_中文.TXT", "note_中文.txt")),
        )
        assertEquals(
            listOf("Photo.JPG", "photo_2.jpg"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("Photo.JPG", "photo.jpg")),
        )

        val longCjkBatch = IncomingShareParser.disambiguateDaemonFilenames(
            listOf("${"中文".repeat(50)}.txt", "${"中文".repeat(50)}.txt", "${"中文".repeat(50)}.txt"),
        )
        assertEquals(3, longCjkBatch.size)
        assertEquals(3, longCjkBatch.map { it.lowercase() }.toSet().size)
        for (name in longCjkBatch) {
            val bytes = name.toByteArray(Charsets.UTF_8).size
            assertTrue("Expected <= 240 UTF-8 bytes, got $bytes", bytes <= IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES)
            assertTrue(name.endsWith(".txt"))
            assertFalse(name.startsWith("."))
        }
        assertTrue(longCjkBatch[1].endsWith("_2.txt"))
        assertTrue(longCjkBatch[2].endsWith("_3.txt"))

        val longTarBatch = IncomingShareParser.disambiguateDaemonFilenames(
            listOf("${"a".repeat(260)}.tar.gz", "${"a".repeat(260)}.tar.gz"),
        )
        assertEquals(2, longTarBatch.size)
        assertEquals(2, longTarBatch.map { it.lowercase() }.toSet().size)
        for (name in longTarBatch) {
            assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_UTF8_BYTES, name.toByteArray(Charsets.UTF_8).size)
            assertTrue(name.endsWith(".tar.gz"))
            assertFalse(name.startsWith("."))
        }
    }
}
