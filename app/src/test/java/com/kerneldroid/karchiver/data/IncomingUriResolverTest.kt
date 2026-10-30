package com.kerneldroid.karchiver.data

import android.os.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingUriResolverTest {

    @Test
    fun normalizeRealPath_mapsFuseAndDataMediaPathsToPrimaryExternalStorage() {
        val primary = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val resolved = IncomingUriResolver.normalizeRealPath("/mnt/user/0/emulated/0/Download/test.zip")
        assertNotNull(resolved)
        assertEquals("$primary/Download/test.zip", resolved?.absolutePath)

        val passThrough = IncomingUriResolver.normalizeRealPath("/mnt/pass_through/0/emulated/0/Telegram/archive.7z")
        assertEquals("$primary/Telegram/archive.7z", passThrough?.absolutePath)

        val dataMedia = IncomingUriResolver.normalizeRealPath("/data/media/0/Documents/files.tar.gz")
        assertEquals("$primary/Documents/files.tar.gz", dataMedia?.absolutePath)
    }

    @Test
    fun normalizeRealPath_mapsRemovableStorageMountPoints() {
        val sdCard = IncomingUriResolver.normalizeRealPath("/mnt/media_rw/1A2B-3C4D/Archives/backup.zip")
        assertEquals("/storage/1A2B-3C4D/Archives/backup.zip", sdCard?.absolutePath)
    }

    @Test
    fun normalizeRealPath_rejectsPseudoPaths() {
        assertNull(IncomingUriResolver.normalizeRealPath("pipe:[12345]"))
        assertNull(IncomingUriResolver.normalizeRealPath("socket:[67890]"))
        assertNull(IncomingUriResolver.normalizeRealPath("/proc/self/fd/42"))
    }
}
