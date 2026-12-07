package com.kerneldroid.karchiver.data.elevation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class CapsTest {

    @Test
    fun capsForReturnsExpectedCapabilitiesPerMode() {
        assertEquals(setOf(Cap.READ_PROTECTED, Cap.WRITE_PROTECTED), capsFor("root"))
        assertEquals(setOf(Cap.READ_PROTECTED), capsFor("shizuku"))
        assertEquals(setOf(Cap.READ_PROTECTED), capsFor("nightzuku"))
        assertEquals(emptySet<Cap>(), capsFor("off"))
        assertEquals(emptySet<Cap>(), capsFor(""))
        assertEquals(emptySet<Cap>(), capsFor("ROOT"))
    }

    @Test
    fun isShizukuBlockedMatchesAppPrivateRootsAndSubpathsOnly() {
        assertTrue(isShizukuBlocked("/data/data"))
        assertTrue(isShizukuBlocked("/data/data/com.example.app"))
        assertTrue(isShizukuBlocked("/data/user"))
        assertTrue(isShizukuBlocked("/data/user/0/com.example.app/files"))

        assertFalse(isShizukuBlocked("/data/data2/com.example"))
        assertFalse(isShizukuBlocked("/data/user_de/0/com.example"))
        assertFalse(isShizukuBlocked("/data/local/tmp"))
        assertFalse(isShizukuBlocked("/storage/emulated/0/Android/data"))
    }

    @Test
    fun requireCapsBlocksNonRootShizukuOnAppPrivateData() {
        for (uid in listOf(null, 2000)) {
            try {
                requireCaps(File("/data/data/com.example.app"), mode = "shizuku", shizukuUid = uid)
                fail("Expected IllegalStateException for shizuku uid=$uid on /data/data")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("SELinux"))
            }
        }
    }

    @Test
    fun requireCapsAllowsRootUidNonShizukuModesAndUnblockedPaths() {
        requireCaps(File("/data/data/com.example.app"), mode = "shizuku", shizukuUid = 0)
        requireCaps(File("/data/user/0/com.example.app"), mode = "root", shizukuUid = null)
        requireCaps(File("/data/data/com.example.app"), mode = "off", shizukuUid = 2000)
        requireCaps(File("/data/local/tmp/file.zip"), mode = "shizuku", shizukuUid = 2000)
    }
}
