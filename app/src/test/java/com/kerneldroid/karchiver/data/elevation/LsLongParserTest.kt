package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LsLongParserTest {

    private val dir = File("/data/data")

    @Test
    fun parsesRegularFile() {
        val output = "-rw-r--r-- 1 root root 12450 2026-09-18 12:34 notes.txt\n"
        val entries = parseLsLong(dir, output, now = 0L)
        assertEquals(1, entries.size)
        val entry = entries.first()
        assertEquals("notes.txt", entry.file.name)
        assertFalse(entry.isDirectory)
        assertEquals(12450L, entry.size)
        assertEquals(0x1A4, entry.mode)
    }

    @Test
    fun parsesDirectoryIgnoringItsSize() {
        val output = "drwxr-xr-x 2 system system 4096 2026-09-18 12:34 files\n"
        val entry = parseLsLong(dir, output, now = 0L).single()
        assertTrue(entry.isDirectory)
        assertEquals(0L, entry.size)
        assertEquals(0x1ED, entry.mode)
    }

    @Test
    fun stripsSymlinkTargetAndKeepsName() {
        val output = "lrwxrwxrwx 1 root root 21 2026-09-18 12:34 sdcard -> /storage/self/primary\n"
        val entry = parseLsLong(dir, output, now = 0L).single()
        assertEquals("sdcard", entry.file.name)
        assertFalse(entry.isDirectory)
    }

    @Test
    fun keepsSpacesInName() {
        val output = "-rw-r--r-- 1 root root 5 2026-09-18 12:34 my notes.txt\n"
        val entry = parseLsLong(dir, output, now = 0L).single()
        assertEquals("my notes.txt", entry.file.name)
    }

    @Test
    fun preservesLeadingSpacesInFilename() {
        val isoOutput = "-rw-r--r-- 1 root root 5 2026-09-18 12:34   leading.txt\n"
        val isoEntry = parseLsLong(dir, isoOutput, now = 0L).single()
        assertEquals("  leading.txt", isoEntry.file.name)

        val legacyOutput = "-rw-r--r-- 1 root root 5 Sep  8 12:34  spaced.txt\n"
        val legacyEntry = parseLsLong(dir, legacyOutput, now = 1_700_000_000_000L).single()
        assertEquals(" spaced.txt", legacyEntry.file.name)
    }

    @Test
    fun skipsTotalAndDotEntries() {
        val output = "total 32\n" +
            "drwxr-xr-x 2 root root 4096 2026-09-18 12:34 .\n" +
            "drwxr-xr-x 2 root root 4096 2026-09-18 12:34 ..\n" +
            "-rw-r--r-- 1 root root 1 2026-09-18 12:34 only.txt\n"
        val entries = parseLsLong(dir, output, now = 0L)
        assertEquals(listOf("only.txt"), entries.map { it.file.name })
    }

    @Test
    fun parsesOldDateFormatWithYearAdjustment() {
        val output = "-rw-r--r-- 1 root root 5 Sep 18 12:34 old.txt\n"
        val refCurrentYear = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 14, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val currentEntry = parseLsLong(dir, output, now = refCurrentYear).single()
        val currentCal = Calendar.getInstance().apply { timeInMillis = currentEntry.modified }
        assertEquals(2026, currentCal.get(Calendar.YEAR))
        assertEquals(Calendar.SEPTEMBER, currentCal.get(Calendar.MONTH))
        assertEquals(18, currentCal.get(Calendar.DAY_OF_MONTH))

        val refRollover = Calendar.getInstance().apply {
            set(2026, Calendar.FEBRUARY, 10, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val rolloverEntry = parseLsLong(dir, output, now = refRollover).single()
        val rolloverCal = Calendar.getInstance().apply { timeInMillis = rolloverEntry.modified }
        assertEquals(2025, rolloverCal.get(Calendar.YEAR))
        assertEquals(Calendar.SEPTEMBER, rolloverCal.get(Calendar.MONTH))
        assertEquals(18, rolloverCal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun setuidBitIsPreserved() {
        assertEquals(0x9ED, permissionsToMode("-rwsr-xr-x"))
        assertEquals(0x9ED, permissionsToMode("-rwsr-xr-x."))
    }

    @Test
    fun unparsableLinesAreSkipped() {
        assertTrue(parseLsLong(dir, "garbage\n\n", now = 0L).isEmpty())
    }

    @Test
    fun resolvesSymlinksToDirectoriesWhenMarkedInSymlinkDirs() {
        val output =
            "lrwxrwxrwx 1 root root 21 2026-09-18 12:34 sdcard -> /storage/self/primary\n" +
            "lrwxrwxrwx 1 root root 11 2026-09-18 12:34 etc -> /system/etc\n" +
            "lrwxrwxrwx 1 root root 15 2026-09-18 12:34 link.txt -> /tmp/real.txt\n"
        val symlinks = extractLsSymlinkNames(output)
        assertEquals(listOf("sdcard", "etc", "link.txt"), symlinks)

        val entries = parseLsLong(
            File("/"),
            output,
            now = 0L,
            symlinkDirs = setOf("sdcard", "etc")
        )
        assertEquals(3, entries.size)
        assertTrue(entries[0].isDirectory)
        assertEquals(0L, entries[0].size)
        assertEquals("sdcard", entries[0].file.name)
        assertTrue(entries[1].isDirectory)
        assertEquals(0L, entries[1].size)
        assertEquals("etc", entries[1].file.name)
        assertFalse(entries[2].isDirectory)
        assertEquals(15L, entries[2].size)
        assertEquals("link.txt", entries[2].file.name)
    }

    @Test
    fun parsesDevDeviceNodesWithSpaceAfterComma() {
        val output =
            "crw-rw-rw- 1 root root 1, 3 2026-09-18 12:34 null\n" +
            "brw------- 1 root root 253,   0 2026-09-18 12:34 dm-0\n" +
            "crw-rw-rw- 1 root root 1,5 Sep 18 12:34 zero\n"
        val entries = parseLsLong(File("/dev"), output, now = 1_700_000_000_000L)
        assertEquals(listOf("null", "dm-0", "zero"), entries.map { it.file.name })
        for (entry in entries) {
            assertFalse(entry.isDirectory)
            assertEquals(0L, entry.size)
        }
    }

    @Test
    fun parsesFeb29InLeapYearWithoutRollingToMarch1() {
        val output = "-rw-r--r-- 1 root root 42 Feb 29 12:34 leap.txt\n"
        val refLeapYear = Calendar.getInstance().apply {
            set(2024, Calendar.MAY, 10, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val entry = parseLsLong(dir, output, now = refLeapYear).single()
        val cal = Calendar.getInstance().apply { timeInMillis = entry.modified }
        assertEquals(2024, cal.get(Calendar.YEAR))
        assertEquals(Calendar.FEBRUARY, cal.get(Calendar.MONTH))
        assertEquals(29, cal.get(Calendar.DAY_OF_MONTH))
        assertEquals(12, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(34, cal.get(Calendar.MINUTE))
    }

    @Test
    fun parsesFeb29InNonLeapYearByRollingBackToPreviousLeapYear() {
        val output = "-rw-r--r-- 1 root root 42 Feb 29 08:15 leap.txt\n"
        val refNonLeap = Calendar.getInstance().apply {
            set(2025, Calendar.JANUARY, 15, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val entry = parseLsLong(dir, output, now = refNonLeap).single()
        val cal = Calendar.getInstance().apply { timeInMillis = entry.modified }
        assertEquals(2024, cal.get(Calendar.YEAR))
        assertEquals(Calendar.FEBRUARY, cal.get(Calendar.MONTH))
        assertEquals(29, cal.get(Calendar.DAY_OF_MONTH))

        val refEarlyLeap = Calendar.getInstance().apply {
            set(2024, Calendar.JANUARY, 15, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val earlyEntry = parseLsLong(dir, output, now = refEarlyLeap).single()
        val earlyCal = Calendar.getInstance().apply { timeInMillis = earlyEntry.modified }
        assertEquals(2020, earlyCal.get(Calendar.YEAR))
        assertEquals(Calendar.FEBRUARY, earlyCal.get(Calendar.MONTH))
        assertEquals(29, earlyCal.get(Calendar.DAY_OF_MONTH))
    }
}
