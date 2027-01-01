package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ElfDriverInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newPaths(): VaultPaths =
        VaultPaths(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))

    private fun writeTempFile(name: String, bytes: ByteArray): File =
        File(tempFolder.root, name).apply { writeBytes(bytes) }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun acceptsLinuxGlibcAndMuslWithSectionHeaders() {
        val glibcFile = writeTempFile(
            "libvulkan_freedreno_glibc.so",
            buildElf64So(
                machine = ElfDriverInspector.EM_AARCH64,
                needed = listOf("libm.so.6", "libc.so.6"),
            ),
        )
        assertEquals(
            ElfDriverClassification.LinuxGlibc,
            ElfDriverInspector.inspectFile(glibcFile, ElfDriverInspector.EM_AARCH64),
        )

        val muslLibcFile = writeTempFile(
            "libvulkan_freedreno_musl1.so",
            buildElf64So(
                machine = ElfDriverInspector.EM_AARCH64,
                needed = listOf("libc.musl-aarch64.so.1"),
            ),
        )
        assertEquals(
            ElfDriverClassification.LinuxMusl,
            ElfDriverInspector.inspectFile(muslLibcFile, ElfDriverInspector.EM_AARCH64),
        )

        val muslLdFile = writeTempFile(
            "libvulkan_freedreno_musl2.so",
            buildElf64So(
                machine = ElfDriverInspector.EM_AARCH64,
                needed = listOf("ld-musl-aarch64.so.1"),
            ),
        )
        assertEquals(
            ElfDriverClassification.LinuxMusl,
            ElfDriverInspector.inspectFile(muslLdFile, ElfDriverInspector.EM_AARCH64),
        )
    }

    @Test
    fun rejectsAndroidBionicDependencies() {
        for (bionicDep in listOf("libc.so", "liblog.so", "libandroid.so", "libnativewindow.so")) {
            val f = writeTempFile(
                "bionic_$bionicDep.so",
                buildElf64So(
                    machine = ElfDriverInspector.EM_AARCH64,
                    needed = listOf("libm.so", bionicDep),
                ),
            )
            assertEquals(
                "Expected AndroidBionic for $bionicDep",
                ElfDriverClassification.AndroidBionic,
                ElfDriverInspector.inspectFile(f, ElfDriverInspector.EM_AARCH64),
            )
        }
    }

    @Test
    fun rejectsWrongArchitectureAndAcceptsMatchingX86_64() {
        val x86So = writeTempFile(
            "libvulkan_x86.so",
            buildElf64So(
                machine = ElfDriverInspector.EM_X86_64,
                needed = listOf("libc.so.6"),
            ),
        )
        assertEquals(
            ElfDriverClassification.WrongArch(ElfDriverInspector.EM_X86_64),
            ElfDriverInspector.inspectFile(x86So, ElfDriverInspector.EM_AARCH64),
        )
        assertEquals(
            ElfDriverClassification.LinuxGlibc,
            ElfDriverInspector.inspectFile(x86So, ElfDriverInspector.EM_X86_64),
        )
    }

    @Test
    fun handlesStrippedSectionHeadersViaPtDynamicAndPtLoadTranslation() {
        val strippedGlibc = writeTempFile(
            "stripped_glibc.so",
            buildStrippedElf64So(
                machine = ElfDriverInspector.EM_AARCH64,
                needed = listOf("libdl.so.2", "libc.so.6"),
                loadVaddrBase = 0x20_000L,
            ),
        )
        assertEquals(
            ElfDriverClassification.LinuxGlibc,
            ElfDriverInspector.inspectFile(strippedGlibc, ElfDriverInspector.EM_AARCH64),
        )

        val strippedBionic = writeTempFile(
            "stripped_bionic.so",
            buildStrippedElf64So(
                machine = ElfDriverInspector.EM_AARCH64,
                needed = listOf("liblog.so", "libc.so"),
                loadVaddrBase = 0x40_000L,
            ),
        )
        assertEquals(
            ElfDriverClassification.AndroidBionic,
            ElfDriverInspector.inspectFile(strippedBionic, ElfDriverInspector.EM_AARCH64),
        )
    }

    @Test
    fun rejectsCorruptNonElfAndMalformedHeaders() {
        val textFile = writeTempFile("not_elf.so", "not an elf binary at all".toByteArray())
        assertTrue(ElfDriverInspector.inspectFile(textFile) is ElfDriverClassification.InvalidElf)

        val tinyFile = writeTempFile("tiny.so", byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        assertTrue(ElfDriverInspector.inspectFile(tinyFile) is ElfDriverClassification.InvalidElf)

        val elf32 = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so.6")).copyOf()
        elf32[4] = 1 // ELFCLASS32
        assertTrue(ElfDriverInspector.inspectFile(writeTempFile("elf32.so", elf32)) is ElfDriverClassification.InvalidElf)

        val bigEndian = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so.6")).copyOf()
        bigEndian[5] = 2 // ELFDATA2MSB
        assertTrue(ElfDriverInspector.inspectFile(writeTempFile("be.so", bigEndian)) is ElfDriverClassification.InvalidElf)

        val etExec = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so.6"), elfType = 2)
        assertTrue(ElfDriverInspector.inspectFile(writeTempFile("exec.so", etExec)) is ElfDriverClassification.InvalidElf)

        val noLibc = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libz.so.1"))
        assertTrue(ElfDriverInspector.inspectFile(writeTempFile("nolibc.so", noLibc)) is ElfDriverClassification.InvalidElf)

        val tooManySections = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so.6")).copyOf()
        ByteBuffer.wrap(tooManySections).order(ByteOrder.LITTLE_ENDIAN).putShort(60, 300)
        assertTrue(ElfDriverInspector.inspectFile(writeTempFile("shnum300.so", tooManySections)) is ElfDriverClassification.InvalidElf)
    }

    @Test
    fun mapsSupportedAbisAndFallsBackSafelyInJvmTests() {
        assertEquals(ElfDriverInspector.EM_AARCH64, ElfDriverInspector.expectedHostElfMachine(arrayOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(ElfDriverInspector.EM_X86_64, ElfDriverInspector.expectedHostElfMachine(arrayOf("x86_64")))
        assertEquals(ElfDriverInspector.EM_AARCH64, ElfDriverInspector.expectedHostElfMachine(emptyArray()))
        assertEquals(ElfDriverInspector.EM_AARCH64, ElfDriverInspector.expectedHostElfMachine())
    }

    @Test
    fun instanceVaultRejectsInvalidDriversWithZeroLeftoverDirectories() {
        val paths = newPaths()
        val vault = InstanceVault(paths)

        // 1. Empty zip -> EMPTY_ARCHIVE
        assertImportFails(vault, paths, "empty.zip", buildZip(emptyList()), DriverImportErrorReason.EMPTY_ARCHIVE)

        // 2. Archive containing only meta.json / ICD json (zero .so) -> EMPTY_ARCHIVE
        val noSoZip = buildZip(
            listOf(
                "meta.json" to """{"name":"adrenotools"}""".toByteArray(),
                "freedreno_icd.json" to """{"ICD":{}}""".toByteArray(),
            ),
        )
        assertImportFails(vault, paths, "only_json.zip", noSoZip, DriverImportErrorReason.EMPTY_ARCHIVE)

        // 3. Standalone non-.so file -> EMPTY_ARCHIVE
        assertImportFails(vault, paths, "freedreno_icd.json", """{"ICD":{}}""".toByteArray(), DriverImportErrorReason.EMPTY_ARCHIVE)

        // 4. Android Bionic .adpkg / .zip -> BIONIC_INCOMPATIBLE
        val bionicSo = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so", "liblog.so"))
        val adpkgZip = buildZip(listOf("vulkan.adreno.so" to bionicSo, "meta.json" to "{}".toByteArray()))
        assertImportFails(vault, paths, "winlator_turnip.adpkg", adpkgZip, DriverImportErrorReason.BIONIC_INCOMPATIBLE)
        assertImportFails(vault, paths, "vulkan.adreno.so", bionicSo, DriverImportErrorReason.BIONIC_INCOMPATIBLE)

        // 5. Mixed archive (valid glibc + one Bionic .so) -> BIONIC_INCOMPATIBLE
        val glibcSo = buildElf64So(ElfDriverInspector.EM_AARCH64, listOf("libc.so.6"))
        val mixedZip = buildZip(listOf("libvulkan_freedreno.so" to glibcSo, "libextra.so" to bionicSo))
        assertImportFails(vault, paths, "mixed.zip", mixedZip, DriverImportErrorReason.BIONIC_INCOMPATIBLE)

        // 6. Wrong architecture (x86_64 on default arm64 host) -> WRONG_ARCH
        val x86So = buildElf64So(ElfDriverInspector.EM_X86_64, listOf("libc.so.6"))
        assertImportFails(vault, paths, "turnip_x86.zip", buildZip(listOf("libvulkan_freedreno.so" to x86So)), DriverImportErrorReason.WRONG_ARCH)

        // 7. Corrupt / non-ELF .so -> INVALID_ELF
        assertImportFails(vault, paths, "corrupt.so", "CORRUPT_DATA".toByteArray(), DriverImportErrorReason.INVALID_ELF)

        // 8. Valid stripped Linux musl .so inside zip succeeds cleanly
        val muslStripped = buildStrippedElf64So(ElfDriverInspector.EM_AARCH64, listOf("ld-musl-aarch64.so.1"))
        val profile = vault.importDriverProfile(
            "turnip_musl.zip",
            ByteArrayInputStream(buildZip(listOf("libvulkan_freedreno.so" to muslStripped))),
        )
        assertEquals("turnip_musl", profile)
        assertNotNull(vault.driverProfileDir(profile))
    }

    private fun assertImportFails(
        vault: InstanceVault,
        paths: VaultPaths,
        fileName: String,
        bytes: ByteArray,
        expectedReason: DriverImportErrorReason,
    ) {
        try {
            vault.importDriverProfile(fileName, ByteArrayInputStream(bytes))
            fail("Expected DriverImportException($expectedReason) for $fileName")
        } catch (e: DriverImportException) {
            assertEquals("Wrong reason for $fileName", expectedReason, e.reason)
            assertTrue("Expected empty driver profiles after rejecting $fileName", vault.listDriverProfiles().isEmpty())
            assertTrue(
                "Expected zero leftover directories under driversRoot after rejecting $fileName",
                paths.driversRoot.listFiles().isNullOrEmpty(),
            )
        }
    }

    companion object {
        /**
         * Builds a minimal valid ELF64 little-endian shared library (`ET_DYN`) with
         * `SHT_NULL`, `SHT_STRTAB`, and `SHT_DYNAMIC` sections.
         */
        internal fun buildElf64So(
            machine: Int,
            needed: List<String>,
            elfType: Int = 3,
        ): ByteArray {
            val (strtab, offsets) = buildStrtab(needed)
            val dynBytes = buildDynamicTable(offsets, strtabVaddr = null, strtabSize = null)

            val ehdrSize = 64
            val shdrSize = 64
            val shnum = 3 // 0: NULL, 1: .dynstr, 2: .dynamic
            val shoff = ehdrSize.toLong()
            val strOff = shoff + (shnum * shdrSize)
            val dynOff = strOff + strtab.size
            val totalSize = (dynOff + dynBytes.size).toInt()

            val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
            writeElf64Header(
                buf = buf,
                elfType = elfType,
                machine = machine,
                phoff = 0L,
                shoff = shoff,
                phentsize = 56,
                phnum = 0,
                shentsize = shdrSize,
                shnum = shnum,
            )

            // Section 0: SHT_NULL (already zeroed)
            // Section 1: SHT_STRTAB (.dynstr)
            writeShdr(buf, shoff.toInt() + shdrSize, shType = 3, shOffset = strOff, shSize = strtab.size.toLong(), shLink = 0)
            // Section 2: SHT_DYNAMIC (.dynamic) linked to section 1
            writeShdr(buf, shoff.toInt() + 2 * shdrSize, shType = 6, shOffset = dynOff, shSize = dynBytes.size.toLong(), shLink = 1)

            buf.position(strOff.toInt())
            buf.put(strtab)
            buf.position(dynOff.toInt())
            buf.put(dynBytes)
            return buf.array()
        }

        /**
         * Builds a stripped ELF64 little-endian shared library (`e_shnum == 0`) that must be
         * inspected via `PT_DYNAMIC` + `PT_LOAD` virtual-to-file-offset translation.
         */
        internal fun buildStrippedElf64So(
            machine: Int,
            needed: List<String>,
            loadVaddrBase: Long = 0x10_000L,
        ): ByteArray {
            val (strtab, offsets) = buildStrtab(needed)
            val ehdrSize = 64
            val phdrSize = 56
            val phnum = 2 // PT_LOAD + PT_DYNAMIC
            val phoff = ehdrSize.toLong()
            val strOff = phoff + phnum * phdrSize
            val strVaddr = loadVaddrBase + (strOff - phoff)
            val dynBytes = buildDynamicTable(offsets, strtabVaddr = strVaddr, strtabSize = strtab.size.toLong())
            val dynOff = strOff + strtab.size
            val dynVaddr = loadVaddrBase + (dynOff - phoff)
            val totalSize = (dynOff + dynBytes.size).toInt()
            val loadFilesz = totalSize.toLong() - phoff

            val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
            writeElf64Header(
                buf = buf,
                elfType = 3,
                machine = machine,
                phoff = phoff,
                shoff = 0L,
                phentsize = phdrSize,
                phnum = phnum,
                shentsize = 64,
                shnum = 0,
            )

            // PT_LOAD covering [phoff .. totalSize) mapped at loadVaddrBase
            writePhdr(buf, phoff.toInt(), pType = 1, pOffset = phoff, pVaddr = loadVaddrBase, pFilesz = loadFilesz)
            // PT_DYNAMIC pointing to dynOff / dynVaddr
            writePhdr(buf, phoff.toInt() + phdrSize, pType = 2, pOffset = dynOff, pVaddr = dynVaddr, pFilesz = dynBytes.size.toLong())

            buf.position(strOff.toInt())
            buf.put(strtab)
            buf.position(dynOff.toInt())
            buf.put(dynBytes)
            return buf.array()
        }

        private fun buildStrtab(strings: List<String>): Pair<ByteArray, List<Long>> {
            val baos = ByteArrayOutputStream()
            baos.write(0) // index 0 is empty string
            val offsets = ArrayList<Long>(strings.size)
            for (s in strings) {
                offsets.add(baos.size().toLong())
                baos.write(s.toByteArray(Charsets.UTF_8))
                baos.write(0)
            }
            return baos.toByteArray() to offsets
        }

        private fun buildDynamicTable(
            neededOffsets: List<Long>,
            strtabVaddr: Long?,
            strtabSize: Long?,
        ): ByteArray {
            val entries = ArrayList<Pair<Long, Long>>()
            for (off in neededOffsets) {
                entries.add(1L to off) // DT_NEEDED
            }
            if (strtabVaddr != null) entries.add(5L to strtabVaddr) // DT_STRTAB
            if (strtabSize != null) entries.add(10L to strtabSize) // DT_STRSZ
            entries.add(0L to 0L) // DT_NULL

            val buf = ByteBuffer.allocate(entries.size * 16).order(ByteOrder.LITTLE_ENDIAN)
            for ((tag, value) in entries) {
                buf.putLong(tag)
                buf.putLong(value)
            }
            return buf.array()
        }

        private fun writeElf64Header(
            buf: ByteBuffer,
            elfType: Int,
            machine: Int,
            phoff: Long,
            shoff: Long,
            phentsize: Int,
            phnum: Int,
            shentsize: Int,
            shnum: Int,
        ) {
            buf.put(0, 0x7F.toByte())
            buf.put(1, 'E'.code.toByte())
            buf.put(2, 'L'.code.toByte())
            buf.put(3, 'F'.code.toByte())
            buf.put(4, 2.toByte()) // ELFCLASS64
            buf.put(5, 1.toByte()) // ELFDATA2LSB
            buf.put(6, 1.toByte()) // EV_CURRENT
            buf.putShort(16, elfType.toShort())
            buf.putShort(18, machine.toShort())
            buf.putInt(20, 1) // EV_CURRENT
            buf.putLong(32, phoff)
            buf.putLong(40, shoff)
            buf.putShort(52, 64.toShort()) // e_ehsize
            buf.putShort(54, phentsize.toShort())
            buf.putShort(56, phnum.toShort())
            buf.putShort(58, shentsize.toShort())
            buf.putShort(60, shnum.toShort())
        }

        private fun writeShdr(
            buf: ByteBuffer,
            offset: Int,
            shType: Int,
            shOffset: Long,
            shSize: Long,
            shLink: Int,
        ) {
            buf.putInt(offset + 4, shType)
            buf.putLong(offset + 24, shOffset)
            buf.putLong(offset + 32, shSize)
            buf.putInt(offset + 40, shLink)
        }

        private fun writePhdr(
            buf: ByteBuffer,
            offset: Int,
            pType: Int,
            pOffset: Long,
            pVaddr: Long,
            pFilesz: Long,
        ) {
            buf.putInt(offset, pType)
            buf.putInt(offset + 4, 5) // PF_R | PF_X
            buf.putLong(offset + 8, pOffset)
            buf.putLong(offset + 16, pVaddr)
            buf.putLong(offset + 24, pVaddr)
            buf.putLong(offset + 32, pFilesz)
            buf.putLong(offset + 40, pFilesz)
            buf.putLong(offset + 48, 0x1000L)
        }
    }
}
