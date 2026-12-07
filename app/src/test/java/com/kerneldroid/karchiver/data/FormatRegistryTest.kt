package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FormatRegistryTest {

    @Test
    fun archiveExtensionsMapToArchiveCategoryAndExpectedMimes() {
        val expected = mapOf(
            "zip" to "application/zip",
            "7z" to "application/x-7z-compressed",
            "rar" to "application/vnd.rar",
            "tar" to "application/x-tar",
            "gz" to "application/gzip",
            "tgz" to "application/gzip",
            "bz2" to "application/x-bzip2",
            "xz" to "application/x-xz",
            "zst" to "application/zstd",
            "lz4" to "application/x-lz4"
        )
        for ((ext, mime) in expected) {
            val info = FormatRegistry.forExtension(ext)
            assertEquals("extension for $ext", ext, info.extension)
            assertEquals("mime for $ext", mime, info.mime)
            assertEquals("category for $ext", FormatCategory.ARCHIVE, info.category)
            assertEquals("icon for $ext", AppSymbols.Archive, info.icon)
            assertTrue("isArchive($ext)", FormatRegistry.isArchive(ext))
            assertFalse("isApp($ext)", FormatRegistry.isApp(ext))
        }
    }

    @Test
    fun compoundArchiveFilenamesResolveViaTrailingExtension() {
        val filenames = listOf(
            "backup.tar.gz",
            "logs.tar.zst",
            "release.tar.xz",
            "dump.tar.bz2",
            "stream.tar.lz4"
        )
        for (name in filenames) {
            val ext = File(name).extension
            assertTrue("$name trailing ext .$ext should be archive", FormatRegistry.isArchive(ext))
        }
        val directCompound = FormatRegistry.forExtension("tar.gz")
        assertEquals(FormatCategory.UNKNOWN, directCompound.category)
        assertEquals("application/octet-stream", directCompound.mime)
    }

    @Test
    fun lookupIsCaseInsensitiveAndStripsSingleLeadingDot() {
        val upper = FormatRegistry.forExtension("ZIP")
        assertEquals(FormatCategory.ARCHIVE, upper.category)
        assertEquals("application/zip", upper.mime)

        val dotted = FormatRegistry.forExtension(".7Z")
        assertEquals(FormatCategory.ARCHIVE, dotted.category)
        assertEquals("application/x-7z-compressed", dotted.mime)

        assertTrue(FormatRegistry.isArchive(".TaR"))
        assertTrue(FormatRegistry.isApp(".ApK"))

        val doubleDot = FormatRegistry.forExtension("..zip")
        assertEquals(FormatCategory.UNKNOWN, doubleDot.category)
        assertEquals("..zip", doubleDot.extension)
    }

    @Test
    fun splitArchiveAndUnknownExtensionsFallBackToOctetStream() {
        val unknownInputs = listOf("z01", "001", "r00", "unknownext", "", ".")
        for (ext in unknownInputs) {
            val info = FormatRegistry.forExtension(ext)
            assertEquals("category for '$ext'", FormatCategory.UNKNOWN, info.category)
            assertEquals("mime for '$ext'", "application/octet-stream", info.mime)
            assertEquals("icon for '$ext'", AppSymbols.InsertDriveFile, info.icon)
            assertFalse("isArchive('$ext')", FormatRegistry.isArchive(ext))
            assertFalse("isApp('$ext')", FormatRegistry.isApp(ext))
        }
        assertEquals("z01", FormatRegistry.forExtension("Z01").extension)
    }

    @Test
    fun appPackagesClassifyAsAppNotArchive() {
        val expected = mapOf(
            "apk" to "application/vnd.android.package-archive",
            "xapk" to "application/x-xapk",
            "apks" to "application/x-apks",
            "apkm" to "application/x-apkm",
            "aab" to "application/x-authorware-bin"
        )
        for ((ext, mime) in expected) {
            val info = FormatRegistry.forExtension(ext)
            assertEquals(FormatCategory.APP, info.category)
            assertEquals(mime, info.mime)
            assertTrue(FormatRegistry.isApp(ext))
            assertFalse(FormatRegistry.isArchive(ext))
        }
    }

    @Test
    fun nonArchiveCategoriesAndDirectorySentinelMapCorrectly() {
        assertEquals(FormatCategory.DOCUMENT, FormatRegistry.forExtension("cbz").category)
        assertEquals(FormatCategory.DOCUMENT, FormatRegistry.forExtension("cbr").category)
        assertFalse(FormatRegistry.isArchive("cbz"))
        assertFalse(FormatRegistry.isArchive("cbr"))

        assertEquals("image/jpeg", FormatRegistry.forExtension("jpg").mime)
        assertEquals("image/jpeg", FormatRegistry.forExtension("jpeg").mime)
        assertEquals(FormatCategory.IMAGE, FormatRegistry.forExtension("avif").category)
        assertEquals(FormatCategory.AUDIO, FormatRegistry.forExtension("opus").category)
        assertEquals(FormatCategory.VIDEO, FormatRegistry.forExtension("mkv").category)
        assertEquals(FormatCategory.SUBTITLE, FormatRegistry.forExtension("srt").category)
        assertEquals("text/yaml", FormatRegistry.forExtension("yml").mime)
        assertEquals(FormatCategory.CODE, FormatRegistry.forExtension("yaml").category)
        assertEquals(FormatCategory.SYSTEM, FormatRegistry.forExtension("iso").category)

        assertEquals("", FormatInfo.DIRECTORY.extension)
        assertEquals("inode/directory", FormatInfo.DIRECTORY.mime)
        assertEquals(FormatCategory.UNKNOWN, FormatInfo.DIRECTORY.category)
        assertEquals(AppSymbols.Folder, FormatInfo.DIRECTORY.icon)
    }

    @Test
    fun isArchiveFileCoversSingleCompoundComicAndSplitArchives() {
        val archives = listOf(
            "archive.zip",
            "ARCHIVE.ZIP",
            "backup.7z",
            "release.rar",
            "bundle.tar",
            "data.gz",
            "data.bz2",
            "data.xz",
            "data.zst",
            "data.lz4",
            "backup.tar.gz",
            "backup.tar.bz2",
            "backup.tar.xz",
            "backup.tar.zst",
            "backup.tar.lz4",
            "short.tgz",
            "short.tbz2",
            "short.tbz",
            "short.txz",
            "short.tzst",
            "short.tlz4",
            "comic.cbz",
            "manga.CBR",
            "split.zip.001",
            "split.7z.001",
            "split.z01",
            "SPLIT.Z12",
            "/storage/emulated/0/Download/nested.tar.zst"
        )
        for (name in archives) {
            assertTrue("Expected $name to be recognized as archive file", FormatRegistry.isArchiveFile(name))
        }

        val nonArchives = listOf(
            "",
            "   ",
            "noext",
            ".zip",
            "trailing.",
            "notes.txt",
            "photo.jpg",
            "app.apk",
            "book.epub",
            "split.zip.abc",
            "split.7z.part"
        )
        for (name in nonArchives) {
            assertFalse("Expected '$name' not to be recognized as archive file", FormatRegistry.isArchiveFile(name))
        }
    }
}
