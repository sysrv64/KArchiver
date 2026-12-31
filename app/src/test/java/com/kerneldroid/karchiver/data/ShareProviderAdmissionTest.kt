package com.kerneldroid.karchiver.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareProviderAdmissionTest {
    private val owner = "com.example.archiver"

    private fun allowed(path: String) =
        ShareProviderAdmission.externalPathAllowed(path.split('/'), owner)

    @Test
    fun externalPolicyKeepsOrdinaryAndOwnFilesButRefusesEveryForeignProtectedComponent() {
        assertTrue(allowed("Download/large archive.zip"))
        assertTrue(allowed("Android/data/$owner/files/sample.txt"))
        assertTrue(allowed("Android/obb/$owner/main.obb"))
        assertTrue(allowed("android/DATA/COM.EXAMPLE.ARCHIVER/files/fixture"))
        assertFalse(allowed("Android/data"))
        assertFalse(allowed("Android/data/com.example.other/files/fixture"))
        assertFalse(allowed("Android/obb/com.example.other/fixture"))
        assertFalse(allowed("Android/data/${owner}.extra/files/fixture"))
        assertFalse(allowed("Android/data/$owner/files/Android/obb/com.example.other/fixture"))
        assertFalse(allowed("Android/obb/com.example.other/Android/data/$owner/files/fixture"))
    }

    @Test
    fun shareOutRequiresAnExplicitRequestAndAFileBelowIt() {
        assertFalse(ShareProviderAdmission.privateRequestPathAllowed(listOf("private.txt")))
        assertFalse(ShareProviderAdmission.privateRequestPathAllowed(listOf("share-123")))
        assertFalse(ShareProviderAdmission.privateRequestPathAllowed(listOf("ordinary", "private.txt")))
        assertTrue(ShareProviderAdmission.privateRequestPathAllowed(listOf("share-123", "file.txt")))
    }
}
