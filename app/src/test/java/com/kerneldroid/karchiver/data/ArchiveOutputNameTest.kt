package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveOutputNameTest {
    @Test
    fun allNamesAreStableAfterServiceRenormalization() {
        for (format in CompressFormat.entries) {
            val ext = "." + format.extension
            val actual = uniqueArchiveOutputName("report" + ext, format, setOf("REPORT" + ext, "report (1)" + ext))
            assertEquals("report (2)" + ext, actual)
            assertEquals(actual, normalizeArchiveName(actual, format))
        }
    }

    @Test
    fun splitVolumesReserveTheirBaseButNotNumericNotes() {
        val names = setOf("photos.zip.001", "photos (1).zip.003", "photos (2).zip.2026")
        assertEquals("photos (2).zip", uniqueArchiveOutputName("photos", CompressFormat.ZIP, names, true))
        assertEquals("photos.zip", uniqueArchiveOutputName("photos", CompressFormat.ZIP, names, false))
    }

    @Test
    fun splitBaseLeavesRoomForItsNumberAndEveryUnicodeCharacter() {
        val stem = "界".repeat(97)
        val first = uniqueArchiveOutputName(stem, CompressFormat.ZIP, emptySet(), true)
        val next = uniqueArchiveOutputName(stem, CompressFormat.ZIP, setOf(first + ".001"), true)
        assertTrue((first + ".001").toByteArray().size <= 255)
        assertTrue((next + ".100").toByteArray().size <= 255)
        assertTrue(next.endsWith(" (1).zip"))
        assertEquals(next, normalizeArchiveName(next, CompressFormat.ZIP))
    }
}
