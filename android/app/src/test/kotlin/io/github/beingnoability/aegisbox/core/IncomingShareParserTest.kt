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
        assertEquals("clean_name.log", IncomingShareParser.sanitizeExchangeFilename("clean\u0000_\u0007name\r\n\u007f.log"))
        assertEquals("中文笔记_2026.pdf", IncomingShareParser.sanitizeExchangeFilename("目录/中文笔记_2026.pdf"))

        val longTar = "${"a".repeat(240)}.tar.gz"
        val sanitizedTar = IncomingShareParser.sanitizeExchangeFilename(longTar)
        assertEquals(180, sanitizedTar.length)
        assertTrue(sanitizedTar.endsWith(".tar.gz"))

        val longPdf = "${"b".repeat(240)}.pdf"
        val sanitizedPdf = IncomingShareParser.sanitizeExchangeFilename(longPdf)
        assertEquals(180, sanitizedPdf.length)
        assertTrue(sanitizedPdf.endsWith(".pdf"))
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
    fun toDaemonExchangeFilename_alignsWithRustAsciiFilterAndNeutralizesLeadingDots() {
        val daemonRegex = Regex("^[A-Za-z0-9._-]+$")

        assertEquals("shared_1", IncomingShareParser.toDaemonExchangeFilename("测试文档"))
        assertEquals("shared_1.pdf", IncomingShareParser.toDaemonExchangeFilename("中文笔记.pdf", index = 1))
        assertEquals("shared_3.tar.gz", IncomingShareParser.toDaemonExchangeFilename("目录/备份.tar.gz", index = 3))
        assertEquals("shared_2", IncomingShareParser.toDaemonExchangeFilename("测试.文档", index = 2))

        // Leading-dot neutralization so files are never hidden by exchange.rs or rejected as . / ..
        assertEquals("env", IncomingShareParser.toDaemonExchangeFilename(".env"))
        assertEquals("env", IncomingShareParser.toDaemonExchangeFilename("..env"))
        assertEquals("shared_1", IncomingShareParser.toDaemonExchangeFilename(".."))
        assertEquals("shared_1", IncomingShareParser.toDaemonExchangeFilename("."))
        assertEquals("shared_4.pdf", IncomingShareParser.toDaemonExchangeFilename("中文..pdf", index = 4))
        assertEquals("hidden.txt", IncomingShareParser.toDaemonExchangeFilename("中文.hidden.txt"))

        val longTar = IncomingShareParser.toDaemonExchangeFilename("${"a".repeat(150)}.tar.gz")
        assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_LENGTH, longTar.length)
        assertTrue(longTar.endsWith(".tar.gz"))
        assertTrue(daemonRegex.matches(longTar))
        assertFalse(longTar.startsWith("."))

        val longPdf = IncomingShareParser.toDaemonExchangeFilename("${"b".repeat(150)}.pdf")
        assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_LENGTH, longPdf.length)
        assertTrue(longPdf.endsWith(".pdf"))
        assertTrue(daemonRegex.matches(longPdf))
        assertFalse(longPdf.startsWith("."))
    }

    @Test
    fun disambiguateDaemonFilenames_deduplicatesPostAsciiCollisionsWithUnderscoreSuffix() {
        val daemonRegex = Regex("^[A-Za-z0-9._-]+$")

        assertEquals(
            listOf("shared_1"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("测试文档")),
        )
        assertEquals(
            listOf("shared_1.pdf", "shared_2.pdf"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("中文笔记.pdf", "实验报告.pdf")),
        )
        assertEquals(
            listOf("report.pdf", "report2.pdf", "report2_2.pdf"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("report.pdf", "report (2).pdf", "report2.pdf")),
        )
        assertEquals(
            listOf("Photo.JPG", "photo_2.jpg"),
            IncomingShareParser.disambiguateDaemonFilenames(listOf("Photo.JPG", "photo.jpg")),
        )

        val longBatch = IncomingShareParser.disambiguateDaemonFilenames(
            listOf("${"a".repeat(150)}.tar.gz", "${"a".repeat(150)}.tar.gz"),
        )
        assertEquals(2, longBatch.size)
        assertEquals(2, longBatch.map { it.lowercase() }.toSet().size)
        for (name in longBatch) {
            assertEquals(IncomingShareParser.MAX_DAEMON_FILENAME_LENGTH, name.length)
            assertTrue(name.endsWith(".tar.gz"))
            assertTrue(daemonRegex.matches(name))
            assertFalse(name.startsWith("."))
        }
    }
}
