package io.github.beingnoability.aegisbox.core

import android.os.Build
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class DriverImportErrorReason {
    BIONIC_INCOMPATIBLE,
    WRONG_ARCH,
    EMPTY_ARCHIVE,
    INVALID_ELF,
}

class DriverImportException(
    val reason: DriverImportErrorReason,
    val detail: String = "",
) : IllegalArgumentException(detail.ifEmpty { reason.name })

sealed class ElfDriverClassification {
    data object LinuxGlibc : ElfDriverClassification()
    data object LinuxMusl : ElfDriverClassification()
    data object AndroidBionic : ElfDriverClassification()
    data class WrongArch(val machine: Int) : ElfDriverClassification()
    data class InvalidElf(val reason: String) : ElfDriverClassification()
}

/**
 * Pure-Kotlin bounded ELF64 little-endian shared library (`ET_DYN`) inspector that rejects
 * Android Bionic drivers (`.adpkg` / Winlator) and mismatched architectures at import time
 * without loading large `.so` files into the JVM heap.
 */
object ElfDriverInspector {
    const val EM_X86_64 = 62
    const val EM_AARCH64 = 183

    private const val ELF_HEADER_SIZE = 64
    private const val EI_CLASS_64 = 2
    private const val EI_DATA_LE = 1
    private const val ET_DYN = 3
    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2
    private const val SHT_STRTAB = 3
    private const val SHT_DYNAMIC = 6
    private const val DT_NULL = 0L
    private const val DT_NEEDED = 1L
    private const val DT_STRTAB = 5L
    private const val DT_STRSZ = 10L
    private const val ELF64_PHDR_MIN_SIZE = 56
    private const val ELF64_SHDR_MIN_SIZE = 64
    private const val ELF64_DYN_ENTRY_SIZE = 16

    private const val MAX_HEADERS = 256
    private const val MAX_HEADER_ENTRY_SIZE = 256
    private const val MAX_DYNAMIC_BYTES = 64 * 1024
    private const val MAX_STRTAB_BYTES = 512 * 1024
    private const val MAX_NEEDED_ENTRIES = 128

    private val BIONIC_NEEDED = setOf(
        "libc.so",
        "liblog.so",
        "libandroid.so",
        "libnativewindow.so",
    )

    fun expectedHostElfMachine(
        supportedAbis: Array<String> = runCatching { Build.SUPPORTED_ABIS }.getOrNull() ?: emptyArray(),
    ): Int = when {
        supportedAbis.any { it == "arm64-v8a" } -> EM_AARCH64
        supportedAbis.any { it == "x86_64" } -> EM_X86_64
        else -> EM_AARCH64
    }

    fun inspectFile(
        file: File,
        expectedMachine: Int = expectedHostElfMachine(),
    ): ElfDriverClassification {
        if (!file.isFile) {
            return ElfDriverClassification.InvalidElf("file not found")
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                inspectRaf(raf, expectedMachine)
            }
        } catch (e: IOException) {
            ElfDriverClassification.InvalidElf("I/O error reading ELF: ${e.message.orEmpty()}")
        }
    }

    private fun inspectRaf(raf: RandomAccessFile, expectedMachine: Int): ElfDriverClassification {
        val fileLen = raf.length()
        if (fileLen < ELF_HEADER_SIZE) {
            return ElfDriverClassification.InvalidElf("file too small for ELF64 header")
        }
        val ehdr = readExact(raf, 0L, ELF_HEADER_SIZE)
        if (ehdr[0] != 0x7F.toByte() ||
            ehdr[1] != 'E'.code.toByte() ||
            ehdr[2] != 'L'.code.toByte() ||
            ehdr[3] != 'F'.code.toByte()
        ) {
            return ElfDriverClassification.InvalidElf("missing ELF magic")
        }
        if ((ehdr[4].toInt() and 0xFF) != EI_CLASS_64) {
            return ElfDriverClassification.InvalidElf("not ELF64")
        }
        if ((ehdr[5].toInt() and 0xFF) != EI_DATA_LE) {
            return ElfDriverClassification.InvalidElf("not little-endian ELF")
        }

        val buf = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN)
        val eType = buf.getShort(16).toInt() and 0xFFFF
        if (eType != ET_DYN) {
            return ElfDriverClassification.InvalidElf("not ET_DYN shared library (e_type=$eType)")
        }
        val eMachine = buf.getShort(18).toInt() and 0xFFFF
        if (eMachine != expectedMachine) {
            return ElfDriverClassification.WrongArch(eMachine)
        }

        val ePhoff = buf.getLong(32)
        val eShoff = buf.getLong(40)
        val ePhentsize = buf.getShort(54).toInt() and 0xFFFF
        val ePhnum = buf.getShort(56).toInt() and 0xFFFF
        val eShentsize = buf.getShort(58).toInt() and 0xFFFF
        val eShnum = buf.getShort(60).toInt() and 0xFFFF

        if (eShnum > MAX_HEADERS) {
            return ElfDriverClassification.InvalidElf("section header count exceeds $MAX_HEADERS")
        }
        if (eShnum > 0 && eShoff > 0L) {
            val shResult = inspectViaSectionHeaders(raf, fileLen, eShoff, eShentsize, eShnum)
            if (shResult != null) return shResult
        }
        return inspectViaProgramHeaders(raf, fileLen, ePhoff, ePhentsize, ePhnum)
    }

    /**
     * Parses `SHT_DYNAMIC` -> linked `SHT_STRTAB` when section headers are present.
     * Returns `null` only if no `SHT_DYNAMIC` section exists so caller can fall back to `PT_DYNAMIC`.
     */
    private fun inspectViaSectionHeaders(
        raf: RandomAccessFile,
        fileLen: Long,
        shoff: Long,
        shentsize: Int,
        shnum: Int,
    ): ElfDriverClassification? {
        if (shentsize !in ELF64_SHDR_MIN_SIZE..MAX_HEADER_ENTRY_SIZE) {
            return ElfDriverClassification.InvalidElf("invalid section header size $shentsize")
        }
        val tableBytes = shnum.toLong() * shentsize.toLong()
        if (!inBounds(shoff, tableBytes, fileLen)) {
            return ElfDriverClassification.InvalidElf("section header table out of bounds")
        }
        val shBuf = ByteBuffer.wrap(readExact(raf, shoff, tableBytes.toInt())).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until shnum) {
            val base = i * shentsize
            if (shBuf.getInt(base + 4) != SHT_DYNAMIC) continue

            val dynOff = shBuf.getLong(base + 24)
            val dynSize = shBuf.getLong(base + 32)
            val shLink = shBuf.getInt(base + 40)
            if (shLink !in 0 until shnum) {
                return ElfDriverClassification.InvalidElf("invalid SHT_DYNAMIC sh_link $shLink")
            }
            val strBase = shLink * shentsize
            if (shBuf.getInt(strBase + 4) != SHT_STRTAB) {
                return ElfDriverClassification.InvalidElf("SHT_DYNAMIC sh_link is not SHT_STRTAB")
            }
            val strOff = shBuf.getLong(strBase + 24)
            val strSize = shBuf.getLong(strBase + 32)
            return parseDynamicAndClassify(raf, fileLen, dynOff, dynSize, strOff, strSize)
        }
        return null
    }

    /**
     * Fallback for stripped ELF64 shared objects (`e_shnum == 0`): resolves `PT_DYNAMIC`,
     * locates `DT_STRTAB` + `DT_STRSZ`, and translates the string table vaddr through `PT_LOAD`.
     */
    private fun inspectViaProgramHeaders(
        raf: RandomAccessFile,
        fileLen: Long,
        phoff: Long,
        phentsize: Int,
        phnum: Int,
    ): ElfDriverClassification {
        if (phnum == 0) {
            return ElfDriverClassification.InvalidElf("missing section and program headers")
        }
        if (phnum > MAX_HEADERS) {
            return ElfDriverClassification.InvalidElf("program header count exceeds $MAX_HEADERS")
        }
        if (phentsize !in ELF64_PHDR_MIN_SIZE..MAX_HEADER_ENTRY_SIZE) {
            return ElfDriverClassification.InvalidElf("invalid program header size $phentsize")
        }
        val tableBytes = phnum.toLong() * phentsize.toLong()
        if (!inBounds(phoff, tableBytes, fileLen)) {
            return ElfDriverClassification.InvalidElf("program header table out of bounds")
        }
        val phBuf = ByteBuffer.wrap(readExact(raf, phoff, tableBytes.toInt())).order(ByteOrder.LITTLE_ENDIAN)

        val loads = ArrayList<PtLoad>(8)
        var dynOff = -1L
        var dynSize = -1L
        for (i in 0 until phnum) {
            val base = i * phentsize
            when (phBuf.getInt(base)) {
                PT_LOAD -> {
                    val pOffset = phBuf.getLong(base + 8)
                    val pVaddr = phBuf.getLong(base + 16)
                    val pFilesz = phBuf.getLong(base + 32)
                    if (pOffset >= 0L && pFilesz > 0L) {
                        loads.add(PtLoad(offset = pOffset, vaddr = pVaddr, filesz = pFilesz))
                    }
                }
                PT_DYNAMIC -> if (dynOff < 0L) {
                    dynOff = phBuf.getLong(base + 8)
                    dynSize = phBuf.getLong(base + 32)
                }
            }
        }
        if (dynOff < 0L) {
            return ElfDriverClassification.InvalidElf("missing PT_DYNAMIC segment")
        }
        if (dynSize <= 0L || dynSize > MAX_DYNAMIC_BYTES || !inBounds(dynOff, dynSize, fileLen)) {
            return ElfDriverClassification.InvalidElf("PT_DYNAMIC out of bounds or exceeds limit")
        }

        val dynBytes = readExact(raf, dynOff, dynSize.toInt())
        val parsed = parseDynamicEntries(dynBytes)
            ?: return ElfDriverClassification.InvalidElf("too many DT_NEEDED entries")
        val strVaddr = parsed.strtabVaddr
            ?: return ElfDriverClassification.InvalidElf("missing DT_STRTAB in PT_DYNAMIC")
        val strSize = parsed.strtabSize
            ?: return ElfDriverClassification.InvalidElf("missing DT_STRSZ in PT_DYNAMIC")
        if (strSize <= 0L || strSize > MAX_STRTAB_BYTES) {
            return ElfDriverClassification.InvalidElf("DT_STRSZ out of bounds or exceeds limit")
        }

        val strFileOff = translateVaddr(loads, strVaddr, strSize, fileLen)
            ?: return ElfDriverClassification.InvalidElf("DT_STRTAB outside PT_LOAD segments")
        val strtab = readExact(raf, strFileOff, strSize.toInt())
        val neededNames = resolveNeededNames(parsed.neededOffsets, strtab)
            ?: return ElfDriverClassification.InvalidElf("invalid DT_NEEDED string offset")
        return classifyNeeded(neededNames)
    }

    private fun parseDynamicAndClassify(
        raf: RandomAccessFile,
        fileLen: Long,
        dynOff: Long,
        dynSize: Long,
        strOff: Long,
        strSize: Long,
    ): ElfDriverClassification {
        if (dynSize <= 0L || dynSize > MAX_DYNAMIC_BYTES || !inBounds(dynOff, dynSize, fileLen)) {
            return ElfDriverClassification.InvalidElf("SHT_DYNAMIC out of bounds or exceeds limit")
        }
        if (strSize <= 0L || strSize > MAX_STRTAB_BYTES || !inBounds(strOff, strSize, fileLen)) {
            return ElfDriverClassification.InvalidElf("SHT_STRTAB out of bounds or exceeds limit")
        }
        val dynBytes = readExact(raf, dynOff, dynSize.toInt())
        val parsed = parseDynamicEntries(dynBytes)
            ?: return ElfDriverClassification.InvalidElf("too many DT_NEEDED entries")
        val strtab = readExact(raf, strOff, strSize.toInt())
        val neededNames = resolveNeededNames(parsed.neededOffsets, strtab)
            ?: return ElfDriverClassification.InvalidElf("invalid DT_NEEDED string offset")
        return classifyNeeded(neededNames)
    }

    private data class PtLoad(val offset: Long, val vaddr: Long, val filesz: Long)

    private data class ParsedDynamic(
        val neededOffsets: List<Long>,
        val strtabVaddr: Long?,
        val strtabSize: Long?,
    )

    private fun parseDynamicEntries(dynBytes: ByteArray): ParsedDynamic? {
        val buf = ByteBuffer.wrap(dynBytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = dynBytes.size / ELF64_DYN_ENTRY_SIZE
        val needed = ArrayList<Long>()
        var strVaddr: Long? = null
        var strSize: Long? = null

        for (i in 0 until count) {
            val off = i * ELF64_DYN_ENTRY_SIZE
            val tag = buf.getLong(off)
            val value = buf.getLong(off + 8)
            when (tag) {
                DT_NULL -> break
                DT_NEEDED -> {
                    if (needed.size >= MAX_NEEDED_ENTRIES) return null
                    needed.add(value)
                }
                DT_STRTAB -> strVaddr = value
                DT_STRSZ -> strSize = value
            }
        }
        return ParsedDynamic(neededOffsets = needed, strtabVaddr = strVaddr, strtabSize = strSize)
    }

    private fun translateVaddr(
        loads: List<PtLoad>,
        vaddr: Long,
        size: Long,
        fileLen: Long,
    ): Long? {
        for (seg in loads) {
            if (java.lang.Long.compareUnsigned(vaddr, seg.vaddr) < 0) continue
            val delta = vaddr - seg.vaddr
            if (delta < 0L || java.lang.Long.compareUnsigned(delta, seg.filesz) >= 0) continue
            val remainingInSeg = seg.filesz - delta
            if (remainingInSeg < size) continue
            if (delta > fileLen - seg.offset) continue
            val fileOff = seg.offset + delta
            if (inBounds(fileOff, size, fileLen)) return fileOff
        }
        return null
    }

    private fun resolveNeededNames(offsets: List<Long>, strtab: ByteArray): List<String>? {
        val names = ArrayList<String>(offsets.size)
        for (offLong in offsets) {
            if (offLong < 0L || offLong >= strtab.size.toLong()) return null
            val start = offLong.toInt()
            var end = start
            while (end < strtab.size && strtab[end] != 0.toByte()) {
                end++
            }
            if (end >= strtab.size) return null
            names.add(String(strtab, start, end - start, Charsets.UTF_8))
        }
        return names
    }

    private fun classifyNeeded(needed: List<String>): ElfDriverClassification {
        if (needed.any { it in BIONIC_NEEDED }) {
            return ElfDriverClassification.AndroidBionic
        }
        if (needed.any { it == "libc.so.6" }) {
            return ElfDriverClassification.LinuxGlibc
        }
        if (needed.any { it.startsWith("libc.musl-") || it.startsWith("ld-musl-") }) {
            return ElfDriverClassification.LinuxMusl
        }
        return ElfDriverClassification.InvalidElf("no recognized Linux libc dependency")
    }

    private fun inBounds(offset: Long, size: Long, fileLen: Long): Boolean =
        offset >= 0L && size >= 0L && offset <= fileLen && size <= fileLen - offset

    private fun readExact(raf: RandomAccessFile, offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        raf.seek(offset)
        raf.readFully(out)
        return out
    }
}
