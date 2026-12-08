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
}
