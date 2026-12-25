package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstalledAppIconSafetyTest {

    @Test
    fun acceptsDirectAppFoldersAcrossSupportedStorageRoots() {
        assertEquals(
            "com.example.app",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/com.example.app")
        )
        assertEquals(
            "com.example.game",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/10/Android/obb/com.example.game")
        )
        assertEquals(
            "com.whatsapp",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/media/com.whatsapp")
        )
        assertEquals(
            "org.telegram.messenger",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/sdcard/Android/data/org.telegram.messenger")
        )
        assertEquals(
            "com.kerneldroid.karchiver",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/mnt/sdcard/Android/data/com.kerneldroid.karchiver/")
        )
        assertEquals(
            "com.vendor.tool_v2",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/ABCD-1234/Android/data/com.vendor.tool_v2")
        )
        assertEquals(
            "com.primary.app",
            InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/self/primary/Android/obb/com.primary.app")
        )
    }

    @Test
    fun rejectsNestedSubfoldersNonAndroidPathsAndUnsafeNames() {
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/com.example.app/files"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/com.example.app/cache"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Download/com.example.app"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/Ringtones"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/.nomedia"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/../data/com.example.app"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/./com.example.app"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/0/Android/data/com.example.app\u0000"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/data/data/com.example.app"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/emulated/notnum/Android/data/com.example.app"))
        assertNull(InstalledAppIconSafety.extractAndroidAppFolderPackage("/storage/self/other/Android/data/com.example.app"))
    }

    @Test
    fun validatesPackageNameSyntax() {
        assertTrue(InstalledAppIconSafety.isValidPackageName("com.example.app"))
        assertTrue(InstalledAppIconSafety.isValidPackageName("a.b"))
        assertFalse(InstalledAppIconSafety.isValidPackageName("single"))
        assertFalse(InstalledAppIconSafety.isValidPackageName("1com.example"))
        assertFalse(InstalledAppIconSafety.isValidPackageName("com..example"))
        assertFalse(InstalledAppIconSafety.isValidPackageName("com.example."))
        assertFalse(InstalledAppIconSafety.isValidPackageName("com.example-bad"))
        assertFalse(InstalledAppIconSafety.isValidPackageName("a." + "b".repeat(255)))
    }
}
