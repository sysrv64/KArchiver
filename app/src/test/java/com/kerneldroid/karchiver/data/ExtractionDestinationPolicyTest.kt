package com.kerneldroid.karchiver.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtractionDestinationPolicyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun missingExtractionDirectoriesAreRoutedWithoutCreatingThem() {
        val ancestor = tmp.newFolder("existing")
        val missing = File(ancestor, "not-created/nested")
        assertTrue(mayWriteExtractionDirectory(missing))
        assertFalse(requireNotNull(missing.parentFile).exists())
        assertTrue(mayWriteExtractionDirectory(ancestor))

        val ordinaryFile = tmp.newFile("regular")
        assertFalse(mayWriteExtractionDirectory(ordinaryFile))
        assertFalse(mayWriteExtractionDirectory(File(ordinaryFile, "not-created")))
    }
}
