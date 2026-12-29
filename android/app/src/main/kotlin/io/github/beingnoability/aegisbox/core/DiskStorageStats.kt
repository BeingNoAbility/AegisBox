package io.github.beingnoability.aegisbox.core

import android.os.StatFs
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class DiskUsageInfo(
    val allocatedBytes: Long = 0L,
    val logicalBytes: Long = 0L,
    val deltaAllocatedBytes: Long = 0L,
)

data class HostStorageSnapshot(
    val totalBytes: Long = 0L,
    val availBytes: Long = 0L,
    val reserveBytes: Long = 0L,
    val safeMaxLinuxGb: Int = 32,
    val safeMaxVolumeGb: Int = 32,
    val safeMaxOciRootfsGb: Int = 32,
    val hasResize2fs: Boolean = true,
    val hostLowStorage: Boolean = false,
) {
    val defaultLinuxDiskGb: Int
        get() = minOf(32, safeMaxLinuxGb).coerceAtLeast(DiskStorageStats.LINUX_MIN_GB)

    val defaultVolumeDiskGb: Int
        get() = minOf(8, safeMaxVolumeGb).coerceAtLeast(DiskStorageStats.OCI_VOLUME_MIN_GB)

    val defaultOciRootfsGb: Int
        get() = minOf(4, safeMaxOciRootfsGb).coerceAtLeast(DiskStorageStats.OCI_ROOTFS_MIN_GB)
}

/**
 * Pure storage accounting & single-source-of-truth host `/data` reserve math matching
 * `runtime/aegis-proto/src/lib.rs` (`host_data_reserve_bytes`, `compute_safe_max_disk_gb`).
 */
object DiskStorageStats {
    const val GIB: Long = 1024L * 1024L * 1024L
    const val MIB: Long = 1024L * 1024L
    const val HOST_MIN_RESERVE_BYTES: Long = 8L * GIB
    const val HOST_MIN_RESERVE_PCT: Long = 10L
    const val HOST_LOW_WARN_BUFFER_BYTES: Long = 2L * GIB

    const val LINUX_MIN_GB: Int = 2
    const val LINUX_MAX_GB: Int = 256
    const val OCI_VOLUME_MIN_GB: Int = 1
    const val OCI_VOLUME_MAX_GB: Int = 128
    const val OCI_ROOTFS_MIN_GB: Int = 1
    const val OCI_ROOTFS_MAX_GB: Int = 64

    fun hostReserveBytes(totalBytes: Long): Long {
        if (totalBytes <= 0L) return 0L
        val pct = (totalBytes / 100L) * HOST_MIN_RESERVE_PCT
        val fixed = if (totalBytes >= 32L * GIB) HOST_MIN_RESERVE_BYTES else 1L * GIB
        return maxOf(pct, fixed)
    }

    fun safeMaxDiskGb(totalBytes: Long, availBytes: Long, categoryMaxGb: Int): Int {
        if (totalBytes <= 0L) return categoryMaxGb
        val reserve = hostReserveBytes(totalBytes)
        val usable = (availBytes - reserve).coerceAtLeast(0L)
        return (usable / GIB).coerceAtMost(categoryMaxGb.toLong()).toInt()
    }

    fun recommendedDeltaSizeGb(baseSizeGb: Int, safeMaxLinuxGb: Int): Int =
        minOf(baseSizeGb, safeMaxLinuxGb.coerceAtLeast(4)).coerceIn(4, 64)

    /**
     * Query real F2FS physical allocated bytes (`st_blocks * 512`) and logical size (`st_size`)
     * for a STOPPED App-owned `app_data_file` image (zero IPC, zero SELinux AVC).
     * Never call on a currently-running instance image (use `LiveInstanceStatus.diskUsedBytes` instead!).
     */
    fun readOfflineImageBytes(file: File): Pair<Long, Long> {
        if (!file.isFile) return 0L to 0L
        return try {
            val st = Os.lstat(file.absolutePath)
            val allocated = st.st_blocks.coerceAtLeast(0L) * 512L
            val logical = st.st_size.coerceAtLeast(0L)
            allocated to logical
        } catch (_: Throwable) {
            // Pure-JVM host unit test fallback (android.system.Os unavailable)
            val len = file.length().coerceAtLeast(0L)
            len to len
        }
    }

    fun fromValues(
        totalBytes: Long,
        availBytes: Long,
        reserveBytesOverride: Long = 0L,
        safeMaxDiskGbOverride: Int = -1,
        hasResize2fs: Boolean = true,
        hostLowStorageOverride: Boolean? = null,
    ): HostStorageSnapshot {
        val reserve = reserveBytesOverride.takeIf { it > 0L } ?: hostReserveBytes(totalBytes)
        val safeBase = safeMaxDiskGbOverride.takeIf { it >= 0 }
            ?: if (totalBytes <= 0L) {
                LINUX_MAX_GB
            } else {
                ((availBytes - reserve).coerceAtLeast(0L) / GIB).coerceAtMost(LINUX_MAX_GB.toLong()).toInt()
            }
        val lowStorage = hostLowStorageOverride
            ?: (totalBytes > 0L && availBytes < reserve + HOST_LOW_WARN_BUFFER_BYTES)
        return HostStorageSnapshot(
            totalBytes = totalBytes,
            availBytes = availBytes,
            reserveBytes = reserve,
            safeMaxLinuxGb = safeBase.coerceAtMost(LINUX_MAX_GB),
            safeMaxVolumeGb = safeBase.coerceAtMost(OCI_VOLUME_MAX_GB),
            safeMaxOciRootfsGb = safeBase.coerceAtMost(OCI_ROOTFS_MAX_GB),
            hasResize2fs = hasResize2fs,
            hostLowStorage = lowStorage,
        )
    }

    fun fromProbeOrFallback(probeJson: JSONObject?, fallbackDir: File?): HostStorageSnapshot {
        var total = probeJson?.optLong("data_total_bytes", 0L) ?: 0L
        var avail = probeJson?.optLong("data_avail_bytes", 0L) ?: 0L
        if (total <= 0L && fallbackDir != null && fallbackDir.exists()) {
            runCatching {
                val sf = StatFs(fallbackDir.absolutePath)
                total = sf.totalBytes
                avail = sf.availableBytes
            }
        }
        return fromValues(
            totalBytes = total,
            availBytes = avail,
            reserveBytesOverride = probeJson?.optLong("data_reserve_bytes", 0L) ?: 0L,
            safeMaxDiskGbOverride = probeJson?.optInt("safe_max_disk_gb", -1) ?: -1,
            hasResize2fs = probeJson?.optBoolean("has_resize2fs", true) ?: true,
            hostLowStorageOverride = if (probeJson?.has("host_low_storage") == true) {
                probeJson.optBoolean("host_low_storage", false)
            } else {
                null
            },
        )
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= GIB -> {
                val gb = safe.toDouble() / GIB.toDouble()
                if (gb >= 100.0) String.format(Locale.US, "%.0f GB", gb)
                else String.format(Locale.US, "%.1f GB", gb)
            }
            safe >= MIB -> String.format(Locale.US, "%d MB", (safe + MIB / 2) / MIB)
            safe >= 1024L -> String.format(Locale.US, "%d KB", safe / 1024L)
            else -> "0 MB"
        }
    }

    /** Human-readable size for individual files (`0..1023 -> "22 B"`, `< 1 MiB -> "1.5 KB"`, `>= 1 MiB -> formatBytes`). */
    fun formatFileSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < MIB -> String.format(Locale.US, "%.1f KB", safe.toDouble() / 1024.0)
            else -> formatBytes(safe)
        }
    }
}
