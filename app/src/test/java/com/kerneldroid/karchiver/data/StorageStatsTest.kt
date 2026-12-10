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
        assertEquals("999 B", formatBytes(999L))
        assertEquals("-1 B", formatBytes(-1L))
        assertEquals("-2000 B", formatBytes(-2000L))
    }

    @Test
    fun formatBytesTransitionsAcrossSiKbMbAndGbBoundaries() {
        assertEquals("1.0 KB", formatBytes(1_000L))
        assertEquals("1.5 KB", formatBytes(1_500L))
        assertEquals("1.0 MB", formatBytes(999_999L))
        assertEquals("1.0 MB", formatBytes(1_000_000L))
        assertEquals("2.5 MB", formatBytes(2_500_000L))
        assertEquals("1.00 GB", formatBytes(1_000_000_000L))
        assertEquals("2.50 GB", formatBytes(2_500_000_000L))
        assertEquals("1.00 TB", formatBytes(1_000_000_000_000L))
        assertEquals("2.00 TB", formatBytes(2_000_000_000_000L))
    }

    @Test
    fun formatBytesUsesUsLocaleRegardlessOfDefaultLocale() {
        Locale.setDefault(Locale.FRANCE)
        assertEquals("1.5 KB", formatBytes(1_500L))
        assertEquals("2.5 MB", formatBytes(2_500_000L))
        assertEquals("2.50 GB", formatBytes(2_500_000_000L))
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
