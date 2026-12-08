package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.PreviewEntry
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveFlowSafetyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun entryPathsPreserveWhitespaceAndRejectUnsafeAliases() {
        assertEquals("folder/ file.txt ", normalizeArchiveEntryPath("./folder\\.// file.txt "))
        for (path in listOf("/file.txt", "../file.txt", "a/../file.txt", "C:\\file.txt", "a\u0000b")) {
            assertEquals(path, "", normalizeArchiveEntryPath(path))
        }
        assertEquals(listOf("folder", " file.txt "), archiveTopLevelNames(listOf("./folder\\x", "folder/y", " file.txt ")))
    }

    @Test
    fun outputAndProviderNamesStayInDestination() {
        assertFalse(isArchiveOutputName("../archive.zip"))
        assertFalse(isArchiveOutputName("a\\archive.zip"))
        assertFalse(isArchiveOutputName(".."))
        assertTrue(isArchiveOutputName("archive.zip"))
        assertEquals("extracted", safeExtractionFolderName("..zip"))
        val root = temporary.newFolder()
        assertEquals(File(root, "file.txt"), uniqueChild(root, "../../file.txt"))
        assertEquals(File(root, "file"), uniqueChild(root, ".."))
    }

    @Test
    fun cutRequiresEveryDescendantToHaveBeenExtracted() {
        val root = temporary.newFolder()
        val folder = File(root, "folder").apply { mkdir() }
        File(folder, "a").writeText("abc")
        val entries = listOf(
            PreviewEntry("folder/a", 3, false, false),
            PreviewEntry("folder/b", 3, false, false)
        )
        assertFalse(stagedSelectionIsComplete(root, listOf("folder"), entries))
        File(folder, "b").writeText("x")
        assertFalse(stagedSelectionIsComplete(root, listOf("folder"), entries))
        File(folder, "b").writeText("abc")
        assertTrue(stagedSelectionIsComplete(root, listOf("folder"), entries))
        File(folder, "b").delete()
        Files.createSymbolicLink(File(folder, "b").toPath(), File(folder, "a").toPath())
        assertFalse(stagedSelectionIsComplete(root, listOf("folder"), entries))
    }

    @Test
    fun nativeBudgetErrorTriggersLimitRetry() {
        assertTrue(isResourceLimitError(RuntimeException("extract failed: limit exceeded: read budget exhausted")))
        assertFalse(isResourceLimitError(RuntimeException("security violation: parent directory")))
    }
}
