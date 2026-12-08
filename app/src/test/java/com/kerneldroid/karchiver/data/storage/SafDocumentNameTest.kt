package com.kerneldroid.karchiver.data.storage

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafDocumentNameTest {
    @Test
    fun rejectsProviderNamesThatEscapeOrAliasDestination() {
        val parent = File("/tmp/staging")
        for (name in listOf("", ".", "..", "../outside", "/absolute", "a/b", "a\\b", "a\u0000b")) {
            assertFalse(name, SafFs.isSafeDocumentName(name))
            assertNull(name, SafFs.safeDocumentChild(parent, name))
        }
    }

    @Test
    fun preservesValidNamesWithoutTrimming() {
        val parent = File("/tmp/staging")
        for (name in listOf(" file.txt ", "a..b", ".hidden", "資料.zip", "a+b")) {
            assertTrue(name, SafFs.isSafeDocumentName(name))
            assertEquals(File(parent, name), SafFs.safeDocumentChild(parent, name))
        }
    }
}
