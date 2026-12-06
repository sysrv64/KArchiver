package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NormalizeArchiveNameTest {

    @Test
    fun replacesCompoundArchiveSuffixWithTargetFormat() {
        assertEquals("backup.zip", normalizeArchiveName("backup.tar.gz", CompressFormat.ZIP))
        assertEquals("backup.7z", normalizeArchiveName("backup.tar.zst", CompressFormat.SEVEN_Z))
        assertEquals("backup.tar.xz", normalizeArchiveName("backup.tar.bz2", CompressFormat.TAR_XZ))
        assertEquals("backup.tar.zst", normalizeArchiveName("backup.tar.lz4", CompressFormat.TAR_ZST))
    }

    @Test
    fun replacesSingleKnownArchiveSuffixCaseInsensitively() {
        assertEquals("Photos.7z", normalizeArchiveName("Photos.ZIP", CompressFormat.SEVEN_Z))
        assertEquals("Docs.tar.gz", normalizeArchiveName("Docs.TGZ", CompressFormat.TAR_GZ))
        assertEquals("Comic.zip", normalizeArchiveName("Comic.cbz", CompressFormat.ZIP))
        assertEquals("Archive.rar", normalizeArchiveName("Archive.tlz4", CompressFormat.RAR))
    }

    @Test
    fun stripsShortAlphanumericUnknownExtensionOnly() {
        assertEquals("notes.zip", normalizeArchiveName("notes.txt", CompressFormat.ZIP))
        assertEquals("config.7z", normalizeArchiveName("config.local", CompressFormat.SEVEN_Z))
        assertEquals(
            "report.backup2026.zip",
            normalizeArchiveName("report.backup2026", CompressFormat.ZIP)
        )
        assertEquals(
            "release.v1-rc.tar.zst",
            normalizeArchiveName("release.v1-rc", CompressFormat.TAR_ZST)
        )
    }

    @Test
    fun trimsWhitespaceAndTrailingDotsAndHandlesBlankFallback() {
        assertEquals("photos.zip", normalizeArchiveName("  photos...  \t", CompressFormat.ZIP))
        assertEquals("archive.zip", normalizeArchiveName("", CompressFormat.ZIP))
        assertEquals("archive.tar.gz", normalizeArchiveName("   \t  ", CompressFormat.TAR_GZ))
        assertEquals("archive.7z", normalizeArchiveName("....", CompressFormat.SEVEN_Z))
    }

    @Test
    fun preservesDotfilesWithoutStrippingLeadingDot() {
        assertEquals(".env.zip", normalizeArchiveName(".env", CompressFormat.ZIP))
        assertEquals(".zip.7z", normalizeArchiveName(".zip", CompressFormat.SEVEN_Z))
    }

    @Test
    fun isRarArchiveDetectsRarAndCbrCaseInsensitively() {
        assertTrue(isRarArchive(File("pack.rar")))
        assertTrue(isRarArchive(File("PACK.RAR")))
        assertTrue(isRarArchive(File("issue.cbr")))
        assertTrue(isRarArchive(File("ISSUE.CBR")))
        assertFalse(isRarArchive(File("pack.zip")))
        assertFalse(isRarArchive(File("issue.cbz")))
        assertFalse(isRarArchive(File("noext")))
    }
}
