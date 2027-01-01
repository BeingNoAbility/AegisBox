package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.security.SecureRandom

/** Result of [VaultPaths.wipeAllVaultData] reporting any files that could not be unlinked by the App UID. */
data class VaultWipeResult(
    val allDeleted: Boolean,
    val remainingPaths: List<String> = emptyList(),
)

/**
 * Directory layout, socket/image/blob/volume path builders, atomic file persistence,
 * architecture detection, and synthetic high-UserId OCI UID allocation strictly confined to
 * `/data/user/0/<pkg>/files/vault/` and `/data/user/0/<pkg>/cache/run/`.
 */
class VaultPaths(
    filesDir: File,
    cacheDir: File,
) {
    constructor(context: Context) : this(context.filesDir, context.cacheDir)

    companion object {
        /**
         * Synthetic high UserId (2000..19999) + unassigned appId (8000..8099 < AID_APP_START 10000):
         * exempt from Android 15+ netd.c eBPF BACKGROUND_MATCH on private CLONE_NEWNET aegis0 TUN,
         * matching Rust `aegis_proto::oci_uid_block_for_instance`.
         */
        fun computeOciUidBase(instId: Int): Int {
            val slot = (instId - 100).coerceAtLeast(0) % 18_000
            return (2_000 + slot) * 100_000 + 8_000
        }

        fun newSessionToken64(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun sha256Hex(file: File): String {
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

        /**
         * Detect the NATIVE kernel architecture (`x86_64` vs `aarch64`).
         * Uses `Os.uname().machine` first, then primary ABI (`SUPPORTED_64_BIT_ABIS.firstOrNull()`),
         * so x86_64 emulators with libhoudini/libndk_translation ARM bridges NEVER mis-download aarch64 rootfs!
         */
        fun deviceArch(): String {
            val machine = runCatching { Os.uname().machine }.getOrNull().orEmpty()
            return when {
                machine == "x86_64" || machine == "amd64" -> "x86_64"
                machine == "aarch64" || machine == "arm64" -> "aarch64"
                else -> {
                    val primaryAbi = runCatching { Build.SUPPORTED_64_BIT_ABIS?.firstOrNull() }.getOrNull()
                    when (primaryAbi) {
                        "x86_64" -> "x86_64"
                        "arm64-v8a" -> "aarch64"
                        else -> {
                            val jvmArch = System.getProperty("os.arch").orEmpty().lowercase()
                            if (jvmArch.contains("x86_64") || jvmArch.contains("amd64")) "x86_64" else "aarch64"
                        }
                    }
                }
            }
        }
    }

    val vaultRoot: File = File(filesDir, "vault").apply { mkdirs() }
    val instancesRoot: File = File(vaultRoot, "instances").apply { mkdirs() }
    val driversRoot: File = File(vaultRoot, "drivers").apply { mkdirs() }
    val cacheRoot: File = File(vaultRoot, "cache").apply { mkdirs() }
    val ociCacheRoot: File = File(vaultRoot, "oci_cache").apply { mkdirs() }
    val ociBlobsDir: File = File(ociCacheRoot, "blobs/sha256").apply { mkdirs() }
    val volumesRoot: File = File(vaultRoot, "volumes").apply { mkdirs() }
    val runRoot: File = File(cacheDir, "run").apply { mkdirs() }

    val manifestFile: File = File(vaultRoot, "instances.json")
    val ociImagesFile: File = File(vaultRoot, "oci_images.json")
    val ociVolumesFile: File = File(vaultRoot, "oci_volumes.json")
    val ociContainersFile: File = File(vaultRoot, "oci_containers.json")
    val ociPodsFile: File = File(vaultRoot, "oci_pods.json")
    val ociMirrorsFile: File = File(vaultRoot, "oci_mirrors.json")
    val settingsFile: File = File(vaultRoot, "settings.json")
    val bootGuardFile: File = File(vaultRoot, "boot_guard.json")

    fun controlSocketPath(): String = File(runRoot, "ctrl.sock").absolutePath

    fun instanceSocketDir(id: Int): File = File(runRoot, "ct_$id").apply { mkdirs() }

    fun newPtySocketPath(seq: Int): String = File(runRoot, "pty_$seq.sock").absolutePath

    fun newExecStreamSocketPath(seq: Int): String = File(runRoot, "exec_$seq.sock").absolutePath

    fun newBackupSocketPath(seq: Int): String = File(runRoot, "backup_$seq.sock").absolutePath

    fun newExchangeExportSocketPath(seq: Int): String = File(runRoot, "xchg_export_$seq.sock").absolutePath

    fun displaySocketPath(id: Int): String = File(instanceSocketDir(id), "display.sock").absolutePath

    fun audioSocketPath(id: Int): String = File(instanceSocketDir(id), "pulse.sock").absolutePath

    fun instanceImageFile(id: Int): File = File(instancesRoot, "inst_$id/rootfs.img")

    fun deltaImageFile(id: Int): File = File(instancesRoot, "inst_$id/delta.img")

    fun ociLogFile(id: Int): File = File(instanceSocketDir(id), "oci.log")

    fun ociBlobFile(digest: String): File {
        val hex = digest.removePrefix("sha256:").lowercase()
        return File(ociBlobsDir, hex)
    }

    fun volumeImageFile(name: String): File = File(volumesRoot, "$name.img")

    fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun wipeAllVaultData(): VaultWipeResult {
        val remaining = mutableListOf<String>()
        wipeDirectoryChildrenNoFollow(vaultRoot, remaining)
        wipeDirectoryChildrenNoFollow(runRoot, remaining)
        vaultRoot.mkdirs()
        instancesRoot.mkdirs()
        driversRoot.mkdirs()
        cacheRoot.mkdirs()
        ociCacheRoot.mkdirs()
        ociBlobsDir.mkdirs()
        volumesRoot.mkdirs()
        runRoot.mkdirs()
        return VaultWipeResult(
            allDeleted = remaining.isEmpty(),
            remainingPaths = remaining.toList(),
        )
    }

    private fun wipeDirectoryChildrenNoFollow(dir: File, remaining: MutableList<String>) {
        val dirPath = dir.toPath()
        if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(dirPath)) {
            if (!dir.delete() && Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                remaining.add(dir.absolutePath)
            }
            return
        }
        val children = dir.listFiles()
        if (children == null) {
            if (Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) {
                remaining.add(dir.absolutePath)
            }
            return
        }
        for (child in children) {
            deleteEntryNoFollow(child, remaining)
        }
    }

    private fun deleteEntryNoFollow(entry: File, remaining: MutableList<String>) {
        val p = entry.toPath()
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(p)) {
            if (!entry.delete() && Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                remaining.add(entry.absolutePath)
            }
            return
        }
        if (entry.isDirectory) {
            val beforeCount = remaining.size
            val children = entry.listFiles()
            if (children == null) {
                remaining.add(entry.absolutePath)
                return
            }
            for (child in children) {
                deleteEntryNoFollow(child, remaining)
            }
            if (!entry.delete() && Files.exists(p, LinkOption.NOFOLLOW_LINKS) && remaining.size == beforeCount) {
                remaining.add(entry.absolutePath)
            }
        } else {
            if (!entry.delete() && Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                remaining.add(entry.absolutePath)
            }
        }
    }
}
