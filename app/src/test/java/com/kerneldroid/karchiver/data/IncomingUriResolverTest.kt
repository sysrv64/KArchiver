package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingUriResolverTest {

    private val primaryRoot = "/storage/emulated/0"

    @Test
    fun normalizeRealPath_mapsFuseAndDataMediaPathsToPrimaryExternalStorage() {
        val resolved = IncomingUriResolver.normalizeRealPath("/mnt/user/0/emulated/0/Download/test.zip", primaryRoot)
        assertNotNull(resolved)
        assertEquals("$primaryRoot/Download/test.zip", resolved?.absolutePath)

        val passThrough = IncomingUriResolver.normalizeRealPath("/mnt/pass_through/0/emulated/0/Telegram/archive.7z", primaryRoot)
        assertEquals("$primaryRoot/Telegram/archive.7z", passThrough?.absolutePath)

        val dataMedia = IncomingUriResolver.normalizeRealPath("/data/media/0/Documents/files.tar.gz", primaryRoot)
        assertEquals("$primaryRoot/Documents/files.tar.gz", dataMedia?.absolutePath)
    }

    @Test
    fun normalizeRealPath_mapsRemovableStorageMountPoints() {
        val sdCard = IncomingUriResolver.normalizeRealPath("/mnt/media_rw/1A2B-3C4D/Archives/backup.zip", primaryRoot)
        assertEquals("/storage/1A2B-3C4D/Archives/backup.zip", sdCard?.absolutePath)
    }

    @Test
    fun normalizeRealPath_rejectsPseudoPaths() {
        assertNull(IncomingUriResolver.normalizeRealPath("pipe:[12345]", primaryRoot))
        assertNull(IncomingUriResolver.normalizeRealPath("socket:[67890]", primaryRoot))
        assertNull(IncomingUriResolver.normalizeRealPath("/proc/self/fd/42", primaryRoot))
    }
}
