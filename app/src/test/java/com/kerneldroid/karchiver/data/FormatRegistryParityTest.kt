package com.kerneldroid.karchiver.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatRegistryParityTest {

    @Test
    fun shorthandTarExtensionsAreRecognizedAsArchives() {
        for (ext in listOf("tgz", "tbz2", "tbz", "txz", "tzst", "tlz4")) {
            assertTrue("Expected .$ext to be archive", FormatRegistry.isArchive(ext))
        }
    }

    @Test
    fun splitArchiveNamesAreDetected() {
        assertTrue(FormatRegistry.isSplitArchiveName("backup.zip.001"))
        assertTrue(FormatRegistry.isSplitArchiveName("backup.z01"))
        assertTrue(FormatRegistry.isSplitArchiveName("backup.7z.001"))
        assertFalse(FormatRegistry.isSplitArchiveName("backup.zip"))
        assertFalse(FormatRegistry.isSplitArchiveName("backup.7z"))
    }

    @Test
    fun editabilityMatchesRustBackendRules() {
        for (name in listOf(
            "a.zip", "a.cbz", "a.7z",
            "a.tar", "a.tar.gz", "a.tgz",
            "a.tar.bz2", "a.tbz2", "a.tbz",
            "a.tar.xz", "a.txz",
            "a.tar.zst", "a.tzst",
            "a.tar.lz4", "a.tlz4"
        )) {
            assertTrue("Expected $name to be editable", FormatRegistry.isEditableArchiveName(name))
        }
        for (name in listOf(
            "a.rar", "a.cbr",
            "a.gz", "a.bz2", "a.xz", "a.zst", "a.lz4",
            "a.zip.001", "a.z01", "a.7z.001"
        )) {
            assertFalse("Expected $name to be read-only", FormatRegistry.isEditableArchiveName(name))
        }
    }
}
