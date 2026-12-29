package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiskStorageStatsTest {

    @Test
    fun hostReserveBytesMatchesRustAegisProto() {
        val gib = DiskStorageStats.GIB
        // 256 GiB phone -> 10% = 25.6 GiB
        assertEquals((256L * gib / 100L) * 10L, DiskStorageStats.hostReserveBytes(256L * gib))
        // 64 GiB phone -> max(8 GiB, 6.4 GiB) = 8 GiB
        assertEquals(8L * gib, DiskStorageStats.hostReserveBytes(64L * gib))
        // Small 16 GiB AVD -> max(1 GiB, 1.6 GiB) = 1.6 GiB
        assertEquals((16L * gib / 100L) * 10L, DiskStorageStats.hostReserveBytes(16L * gib))
        // Tiny 6 GiB AVD -> max(1 GiB, 0.6 GiB) = 1 GiB
        assertEquals(1L * gib, DiskStorageStats.hostReserveBytes(6L * gib))
        assertEquals(0L, DiskStorageStats.hostReserveBytes(0L))
    }

    @Test
    fun safeMaxDiskGbRespectsReserveAndCategoryCaps() {
        val gib = DiskStorageStats.GIB
        assertEquals(12, DiskStorageStats.safeMaxDiskGb(64L * gib, 20L * gib, DiskStorageStats.LINUX_MAX_GB))
        assertEquals(0, DiskStorageStats.safeMaxDiskGb(64L * gib, 5L * gib, DiskStorageStats.LINUX_MAX_GB))
        assertEquals(256, DiskStorageStats.safeMaxDiskGb(512L * gib, 400L * gib, DiskStorageStats.LINUX_MAX_GB))
        assertEquals(128, DiskStorageStats.safeMaxDiskGb(512L * gib, 400L * gib, DiskStorageStats.OCI_VOLUME_MAX_GB))
        assertEquals(64, DiskStorageStats.safeMaxDiskGb(512L * gib, 400L * gib, DiskStorageStats.OCI_ROOTFS_MAX_GB))
    }

    @Test
    fun recommendedDeltaSizeScalesSafelyWithBaseAndHostCap() {
        assertEquals(4, DiskStorageStats.recommendedDeltaSizeGb(2, 64))
        assertEquals(32, DiskStorageStats.recommendedDeltaSizeGb(32, 80))
        assertEquals(20, DiskStorageStats.recommendedDeltaSizeGb(64, 20))
        assertEquals(64, DiskStorageStats.recommendedDeltaSizeGb(256, 180))
    }

    @Test
    fun formatBytesProducesCalmTabularReadings() {
        assertEquals("0 MB", DiskStorageStats.formatBytes(0L))
        assertEquals("512 KB", DiskStorageStats.formatBytes(512L * 1024L))
        assertEquals("680 MB", DiskStorageStats.formatBytes(680L * DiskStorageStats.MIB))
        assertEquals("1.5 GB", DiskStorageStats.formatBytes((1.5 * DiskStorageStats.GIB).toLong()))
        assertEquals("128 GB", DiskStorageStats.formatBytes(128L * DiskStorageStats.GIB))
    }

    @Test
    fun formatFileSizeFormatsSmallBytesKilobytesAndMegabytesAccurately() {
        assertEquals("0 B", DiskStorageStats.formatFileSize(0L))
        assertEquals("22 B", DiskStorageStats.formatFileSize(22L))
        assertEquals("99 B", DiskStorageStats.formatFileSize(99L))
        assertEquals("1023 B", DiskStorageStats.formatFileSize(1023L))
        assertEquals("1.0 KB", DiskStorageStats.formatFileSize(1024L))
        assertEquals("1.5 KB", DiskStorageStats.formatFileSize(1536L))
        assertEquals("2 MB", DiskStorageStats.formatFileSize(2L * DiskStorageStats.MIB))
        assertEquals("1.5 GB", DiskStorageStats.formatFileSize((1.5 * DiskStorageStats.GIB).toLong()))
    }

    @Test
    fun fromValuesComputesSingleSourceOfTruthSnapshot() {
        val gib = DiskStorageStats.GIB
        val snap = DiskStorageStats.fromValues(
            totalBytes = 256L * gib,
            availBytes = 120L * gib,
            reserveBytesOverride = 25L * gib,
            safeMaxDiskGbOverride = 95,
            hasResize2fs = true,
            hostLowStorageOverride = false,
        )
        assertEquals(95, snap.safeMaxLinuxGb)
        assertEquals(95, snap.safeMaxVolumeGb)
        assertEquals(64, snap.safeMaxOciRootfsGb)
        assertEquals(32, snap.defaultLinuxDiskGb)
        assertTrue(snap.hasResize2fs)
        assertFalse(snap.hostLowStorage)

        val lowSnap = DiskStorageStats.fromValues(
            totalBytes = 64L * gib,
            availBytes = 9L * gib,
            hasResize2fs = false,
        )
        assertEquals(1, lowSnap.safeMaxLinuxGb)
        assertEquals(2, lowSnap.defaultLinuxDiskGb)
        assertFalse(lowSnap.hasResize2fs)
        assertTrue(lowSnap.hostLowStorage)
    }
}
