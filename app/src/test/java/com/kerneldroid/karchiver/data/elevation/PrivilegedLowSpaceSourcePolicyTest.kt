package com.kerneldroid.karchiver.data.elevation

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PrivilegedLowSpaceSourcePolicyTest {
    @Test
    fun acceptsOnlyArchiveOnTheOwnersEmulatedExternalStorage() {
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.ZIP", 10_001))
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/10/Android/obb/com.example/maps.tar", 1_010_001))
        assertNotNull(lowSpaceSourceComponents("/storage/emulated/0/Android/obb/com.example/comics.cbz", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/10/Android/obb/com.example/maps.tar", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/archive.tar.gz", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/ABCD-1234/Android/data/com.example/files/backup.zip", 10_001))
    }

    @Test
    fun refusesUnsupportedRootsAliasesAndAmbiguousNames() {
        assertNull(lowSpaceSourceComponents("/sdcard/Android/data/com.example/files/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/data/user/0/com.example/files/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Download/backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files//backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/./backup.zip", 10_001))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.zip", 2000))
        assertNull(lowSpaceSourceComponents("/storage/emulated/0/Android/data/com.example/files/backup.zip", 0))
    }
}
