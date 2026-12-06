package com.kerneldroid.karchiver.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

class StorageStatsTest {

    private lateinit var previousLocale: Locale

    @Before
    fun setUpLocale() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(previousLocale)
    }

    @Test
    fun formatBytesHandlesZeroNegativeAndByteUpperBound() {
        assertEquals("0 B", formatBytes(0L))
        assertEquals("1 B", formatBytes(1L))
        assertEquals("1023 B", formatBytes(1023L))
        assertEquals("-1 B", formatBytes(-1L))
        assertEquals("-2048 B", formatBytes(-2048L))
    }

    @Test
    fun formatBytesTransitionsAcrossKbMbAndGbBoundaries() {
        assertEquals("1.0 KB", formatBytes(1024L))
        assertEquals("1.5 KB", formatBytes(1536L))
        assertEquals("1024.0 KB", formatBytes(1024L * 1024L - 1L))
        assertEquals("1.0 MB", formatBytes(1024L * 1024L))
        assertEquals("2.5 MB", formatBytes(2L * 1024L * 1024L + 512L * 1024L))
        assertEquals("1.00 GB", formatBytes(1024L * 1024L * 1024L))
        assertEquals("2.50 GB", formatBytes(2L * 1024L * 1024L * 1024L + 512L * 1024L * 1024L))
        assertEquals("2048.00 GB", formatBytes(2048L * 1024L * 1024L * 1024L))
    }

    @Test
    fun volumeStatsComputesUsedBytesAndFractionWithClamping() {
        val normal = VolumeStats("Internal", "/storage/emulated/0", freeBytes = 250L, totalBytes = 1000L)
        assertEquals(750L, normal.usedBytes)
        assertEquals(0.75f, normal.usedFraction, 1e-6f)

        val full = VolumeStats("Internal", "/storage/emulated/0", freeBytes = 0L, totalBytes = 1000L)
        assertEquals(1000L, full.usedBytes)
        assertEquals(1.0f, full.usedFraction, 1e-6f)

        val freeExceedsTotal = VolumeStats("SD", "/storage/ABCD-1234", freeBytes = 2000L, totalBytes = 1000L)
        assertEquals(0L, freeExceedsTotal.usedBytes)
        assertEquals(0f, freeExceedsTotal.usedFraction, 1e-6f)

        val zeroTotal = VolumeStats("Empty", "/mnt/empty", freeBytes = 0L, totalBytes = 0L)
        assertEquals(0L, zeroTotal.usedBytes)
        assertEquals(0f, zeroTotal.usedFraction, 1e-6f)
    }
}
