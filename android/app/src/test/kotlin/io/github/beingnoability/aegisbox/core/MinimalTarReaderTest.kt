package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class MinimalTarReaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeTarHeader(
        out: ByteArrayOutputStream,
        name: String,
        size: Long,
        typeFlag: Char,
        linkName: String = "",
        prefix: String = "",
    ) {
        val hdr = ByteArray(512)
        fun putStr(off: Int, maxLen: Int, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            System.arraycopy(b, 0, hdr, off, minOf(b.size, maxLen))
        }
        putStr(0, 100, name)
        putStr(100, 8, "0000644\u0000")
        putStr(108, 8, "0000000\u0000")
        putStr(116, 8, "0000000\u0000")
        putStr(124, 12, String.format("%011o\u0000", size))
        putStr(136, 12, "00000000000\u0000")
        for (i in 148 until 156) hdr[i] = ' '.code.toByte()
        hdr[156] = typeFlag.code.toByte()
        putStr(157, 100, linkName)
        putStr(257, 6, "ustar\u0000")
        putStr(263, 2, "00")
        putStr(345, 155, prefix)
        var sum = 0
        for (b in hdr) sum += (b.toInt() and 0xFF)
        putStr(148, 8, String.format("%06o\u0000 ", sum))
        out.write(hdr)
    }

    private fun writeEntry(
        out: ByteArrayOutputStream,
        name: String,
        content: ByteArray = ByteArray(0),
        typeFlag: Char = '0',
        linkName: String = "",
        prefix: String = "",
    ) {
        writeTarHeader(out, name, content.size.toLong(), typeFlag, linkName, prefix)
        if (content.isNotEmpty()) {
            out.write(content)
            val pad = ((512 - (content.size % 512)) % 512)
            if (pad > 0) out.write(ByteArray(pad))
        }
    }

    private fun finishTar(out: ByteArrayOutputStream): ByteArray {
        out.write(ByteArray(1024)) // EOF two zero blocks
        return out.toByteArray()
    }

    private fun buildPaxRecord(key: String, value: String): ByteArray {
        val body = " $key=$value\n"
        var total = body.toByteArray(Charsets.UTF_8).size + 1
        while (true) {
            val line = "$total$body"
            val len = line.toByteArray(Charsets.UTF_8).size
            if (len == total) return line.toByteArray(Charsets.UTF_8)
            total = len
        }
    }

    @Test
    fun extractsRegularFilesAndNestedDirectories() {
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "dir/sub/", typeFlag = '5')
        writeEntry(baos, "dir/sub/hello.txt", "hello-aegis".toByteArray())
        writeEntry(baos, "./root.json", """{"ok":true}""".toByteArray())
        val dest = tempFolder.newFolder("out_reg")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)

        assertEquals("hello-aegis", File(dest, "dir/sub/hello.txt").readText())
        assertEquals("""{"ok":true}""", File(dest, "root.json").readText())
    }

    @Test
    fun extractsPaxExtendedHeaderPathsOver100Bytes() {
        val longPath = "blobs/sha256/" + "a".repeat(60) + "/" + "b".repeat(60) + "/layer.tar"
        assertTrue(longPath.length > 100)
        val baos = ByteArrayOutputStream()
        val paxPayload = buildPaxRecord("path", longPath) + buildPaxRecord("size", "11")
        writeEntry(baos, "PaxHeaders/f", paxPayload, typeFlag = 'x')
        writeEntry(baos, "truncated_placeholder", "pax-content".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_pax")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)

        assertEquals("pax-content", File(dest, longPath).readText())
    }

    @Test
    fun extractsGnuLongNameHeaderOver100Bytes() {
        val longPath = "very/deep/" + "segment_".repeat(16) + "file.bin"
        assertTrue(longPath.length > 100)
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "././@LongLink", (longPath + "\u0000").toByteArray(), typeFlag = 'L')
        writeEntry(baos, "short", "gnu-long-ok".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_gnu")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)

        assertEquals("gnu-long-ok", File(dest, longPath).readText())
    }

    @Test
    fun skipsGlobalPaxHeaderWithoutClobberingNextEntry() {
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "pax_global_header", buildPaxRecord("comment", "global-meta"), typeFlag = 'g')
        writeEntry(baos, "manifest.json", "[]".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_global_pax")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)

        assertEquals("[]", File(dest, "manifest.json").readText())
    }

    @Test
    fun rejectsTarSlipRelativeTraversalEntries() {
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "../../escape.txt", "pwn".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_slip")

        try {
            OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)
            fail("Expected tar-slip to throw SecurityException")
        } catch (_: SecurityException) {
            assertFalse(File(dest.parentFile, "escape.txt").exists())
        }
    }

    @Test
    fun normalizesSafeAbsolutePathsInsideDestAndRejectsRootOrTraversal() {
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "/normalized/inside.txt", "safe".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_abs")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)
        assertEquals("safe", File(dest, "normalized/inside.txt").readText())

        // Leading slash combined with traversal MUST be rejected
        val bad = ByteArrayOutputStream()
        writeEntry(bad, "/foo/../../outside.txt", "bad".toByteArray(), typeFlag = '0')
        try {
            OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(bad)), tempFolder.newFolder("out_abs_bad"))
            fail("Expected absolute traversal to be rejected")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun rejectsEscapingSymlinksAndIgnoresBenignInternalSymlinks() {
        // Escaping relative symlink
        val escRel = ByteArrayOutputStream()
        writeEntry(escRel, "sub/link", ByteArray(0), typeFlag = '2', linkName = "../../../etc/passwd")
        try {
            OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(escRel)), tempFolder.newFolder("out_sym1"))
            fail("Expected escaping relative symlink to throw SecurityException")
        } catch (_: SecurityException) {
            // Expected
        }

        // Escaping absolute symlink
        val escAbs = ByteArrayOutputStream()
        writeEntry(escAbs, "link_abs", ByteArray(0), typeFlag = '2', linkName = "/etc/shadow")
        try {
            OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(escAbs)), tempFolder.newFolder("out_sym2"))
            fail("Expected escaping absolute symlink to throw SecurityException")
        } catch (_: SecurityException) {
            // Expected
        }

        // Benign internal symlink is skipped safely (not created on disk)
        val benign = ByteArrayOutputStream()
        writeEntry(benign, "a/target.txt", "ok".toByteArray(), typeFlag = '0')
        writeEntry(benign, "a/link.txt", ByteArray(0), typeFlag = '2', linkName = "target.txt")
        val destBenign = tempFolder.newFolder("out_sym3")
        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(benign)), destBenign)
        assertTrue(File(destBenign, "a/target.txt").isFile)
        assertFalse(File(destBenign, "a/link.txt").exists())
    }

    @Test
    fun skipsCharAndBlockDevicesSafelyWithoutCreatingNodes() {
        val baos = ByteArrayOutputStream()
        writeEntry(baos, "dev/null", ByteArray(0), typeFlag = '3') // char device
        writeEntry(baos, "dev/sda", ByteArray(0), typeFlag = '4') // block device
        writeEntry(baos, "dev/fifo0", ByteArray(0), typeFlag = '6') // FIFO
        writeEntry(baos, "ok.txt", "clean".toByteArray(), typeFlag = '0')
        val dest = tempFolder.newFolder("out_dev")

        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(baos)), dest)

        assertFalse(File(dest, "dev/null").exists())
        assertFalse(File(dest, "dev/sda").exists())
        assertFalse(File(dest, "dev/fifo0").exists())
        assertEquals("clean", File(dest, "ok.txt").readText())
    }

    @Test
    fun handlesConfinedHardlinksAndRejectsEscapingHardlinks() {
        val okTar = ByteArrayOutputStream()
        writeEntry(okTar, "layer1/blob.tar", "layer-bytes".toByteArray(), typeFlag = '0')
        writeEntry(okTar, "layer2/blob.tar", ByteArray(0), typeFlag = '1', linkName = "layer1/blob.tar")
        val dest = tempFolder.newFolder("out_hl_ok")
        OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(okTar)), dest)
        assertEquals("layer-bytes", File(dest, "layer2/blob.tar").readText())

        val badTar = ByteArrayOutputStream()
        writeEntry(badTar, "layer2/blob.tar", ByteArray(0), typeFlag = '1', linkName = "../../etc/hosts")
        try {
            OciArchiveImporter.extractMinimalTar(ByteArrayInputStream(finishTar(badTar)), tempFolder.newFolder("out_hl_bad"))
            fail("Expected escaping hardlink to throw SecurityException")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun extractsGzippedTarStreamCleanly() {
        val tarBuf = ByteArrayOutputStream()
        writeEntry(tarBuf, "blobs/sha256/config.json", """{"os":"linux"}""".toByteArray(), typeFlag = '0')
        val gzBuf = ByteArrayOutputStream()
        GZIPOutputStream(gzBuf).use { it.write(finishTar(tarBuf)) }

        val dest = tempFolder.newFolder("out_gz")
        GZIPInputStream(ByteArrayInputStream(gzBuf.toByteArray())).use { gz ->
            OciArchiveImporter.extractMinimalTar(gz, dest)
        }
        assertEquals("""{"os":"linux"}""", File(dest, "blobs/sha256/config.json").readText())
    }
}
