package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IncomingUriResolverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun normalizesPrimaryUser0Paths() {
        val root = "/storage/emulated/0"
        assertEquals(
            "/storage/emulated/0/Download/archive.zip",
            IncomingUriResolver.normalizeRealPath("/mnt/user/0/emulated/0/Download/archive.zip", root)?.path
        )
        assertEquals(
            "/storage/emulated/0/Docs/test.7z",
            IncomingUriResolver.normalizeRealPath("/mnt/pass_through/0/emulated/0/Docs/test.7z", root)?.path
        )
        assertEquals(
            "/storage/emulated/0/a.rar",
            IncomingUriResolver.normalizeRealPath("/data/media/0/a.rar", root)?.path
        )
    }

    @Test
    fun normalizesChromeOsUser10Paths() {
        val root = "/storage/emulated/10"
        assertEquals(
            "/storage/emulated/10/Download/report.zip",
            IncomingUriResolver.normalizeRealPath("/mnt/user/10/emulated/10/Download/report.zip", root)?.path
        )
        assertEquals(
            "/storage/emulated/10/Archive/data.7z",
            IncomingUriResolver.normalizeRealPath("/mnt/pass_through/10/emulated/10/Archive/data.7z", root)?.path
        )
        assertEquals(
            "/storage/emulated/10/Downloads/pack.rar",
            IncomingUriResolver.normalizeRealPath("/mnt/runtime/write/emulated/10/Downloads/pack.rar", root)?.path
        )
        assertEquals(
            "/storage/emulated/10/work.tar.zst",
            IncomingUriResolver.normalizeRealPath("/data/media/10/work.tar.zst", root)?.path
        )
        assertEquals(
            "/mnt/chromeos/MyFiles/Downloads/file.zip",
            IncomingUriResolver.normalizeRealPath("/mnt/chromeos/MyFiles/Downloads/file.zip", root)?.path
        )
    }

    @Test
    fun rejectsProcAndPipePaths() {
        assertNull(IncomingUriResolver.normalizeRealPath("/proc/self/fd/42", "/storage/emulated/10"))
        assertNull(IncomingUriResolver.normalizeRealPath("pipe:[12345]", "/storage/emulated/10"))
    }

    @Test
    fun sanitizeIncomingFileNameStripsSeparatorsControlCharsAndDotNames() {
        assertEquals("archive.zip", IncomingUriResolver.sanitizeIncomingFileName("foo/bar/archive.zip"))
        assertEquals("archive.zip", IncomingUriResolver.sanitizeIncomingFileName("C:\\temp\\archive.zip"))
        assertEquals("clean.7z", IncomingUriResolver.sanitizeIncomingFileName("cl\u0000e\nan\r\t.7z"))
        assertTrue(IncomingUriResolver.sanitizeIncomingFileName("..").startsWith("incoming-"))
        assertTrue(IncomingUriResolver.sanitizeIncomingFileName(".").startsWith("incoming-"))
        assertTrue(IncomingUriResolver.sanitizeIncomingFileName("../../").startsWith("incoming-"))
        assertTrue(IncomingUriResolver.sanitizeIncomingFileName(null).startsWith("incoming-"))
    }

    @Test
    fun copyStreamWithLimitEnforcesCapAndDeletesPartialFile() {
        val okOut = File(tempFolder.root, "ok.bin")
        val okData = ByteArray(1024) { 0x2A }
        assertTrue(IncomingUriResolver.copyStreamWithLimit(okData.inputStream(), okOut, maxBytes = 1024))
        assertTrue(okOut.isFile)
        assertEquals(1024L, okOut.length())

        val tooBigOut = File(tempFolder.root, "too-big.bin")
        val tooBigData = ByteArray(2048) { 0x55 }
        assertFalse(IncomingUriResolver.copyStreamWithLimit(tooBigData.inputStream(), tooBigOut, maxBytes = 1024))
        assertFalse(tooBigOut.exists())
    }

    @Test
    fun resolveFileProviderPathPreservesPlusSignInFilename() {
        val externalRoot = tempFolder.newFolder("ext_root")
        val downloadsDir = File(externalRoot, "Download").apply { mkdirs() }
        val cppZip = File(downloadsDir, "C++.zip").apply { writeText("zipdata") }
        val spaceZip = File(downloadsDir, "C  .zip").apply { writeText("wrong-file") }

        val resolved = IncomingUriResolver.resolveFileProviderPathFromRaw(
            rawPath = "/external/Download/C++.zip",
            authorityPackage = null,
            externalRoot = externalRoot,
            downloadsDir = downloadsDir
        )
        assertEquals(cppZip.canonicalFile, resolved?.canonicalFile)
        assertTrue(spaceZip.exists())
    }

    @Test
    fun resolveDownloadsFallbackRejectsTraversalAndSizeMismatch() {
        val downloadsDir = tempFolder.newFolder("dl_root")
        val target = File(downloadsDir, "report.zip").apply { writeBytes(ByteArray(42)) }
        val outside = File(tempFolder.root, "secret.zip").apply { writeBytes(ByteArray(10)) }

        assertEquals(
            target.canonicalFile,
            IncomingUriResolver.resolveDownloadsFallbackFile("report.zip", 42L, downloadsDir)?.canonicalFile
        )
        assertEquals(
            target.canonicalFile,
            IncomingUriResolver.resolveDownloadsFallbackFile("report.zip", null, downloadsDir)?.canonicalFile
        )
        assertNull(
            "Size mismatch must not return unrelated file",
            IncomingUriResolver.resolveDownloadsFallbackFile("report.zip", 999L, downloadsDir)
        )
        assertNull(
            "Path traversal must be rejected",
            IncomingUriResolver.resolveDownloadsFallbackFile("../secret.zip", 10L, downloadsDir)
        )
        assertNull(
            "Subdirectory path must be rejected",
            IncomingUriResolver.resolveDownloadsFallbackFile("sub/report.zip", 42L, downloadsDir)
        )
        assertTrue(outside.exists())
    }

    @Test
    fun isInsideAppDataDirRejectsIncomingCacheByDefault() {
        val dataDir = tempFolder.newFolder("app_data")
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val incomingFile = File(dataDir, "cache/incoming/uuid/secret.zip").apply {
            parentFile?.mkdirs()
            writeText("cached")
        }
        val dbFile = File(dataDir, "databases/history.db").apply {
            parentFile?.mkdirs()
            writeText("db")
        }
        val externalFile = tempFolder.newFile("external.zip")

        assertTrue(IncomingUriResolver.isInsideAppDataDir(incomingFile, dataDir))
        assertFalse(IncomingUriResolver.isInsideAppDataDir(incomingFile, dataDir, allowedSubdir = cacheDir))
        assertTrue(IncomingUriResolver.isInsideAppDataDir(dbFile, dataDir, allowedSubdir = cacheDir))
        assertFalse(IncomingUriResolver.isInsideAppDataDir(externalFile, dataDir))
    }

    @Test
    fun resolveDownloadsRawPathRejectsTraversalAndRelativePaths() {
        val dir = tempFolder.newFolder("raw_dl")
        val valid = File(dir, "ok.zip").apply { writeText("ok") }

        assertEquals(
            valid.canonicalFile,
            IncomingUriResolver.resolveDownloadsRawPath("raw:${valid.absolutePath}")?.canonicalFile
        )
        assertNull(IncomingUriResolver.resolveDownloadsRawPath("raw:"))
        assertNull(IncomingUriResolver.resolveDownloadsRawPath("raw:relative/ok.zip"))
        assertNull(IncomingUriResolver.resolveDownloadsRawPath("raw:${dir.absolutePath}/../${dir.name}/ok.zip"))
        assertNull(IncomingUriResolver.resolveDownloadsRawPath("msf:123"))
    }
}
