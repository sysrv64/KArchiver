package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveSelectionTest {
    private val rows = listOf(
        ExplorerRow("a/one file", "one file", false, 11),
        ExplorerRow("a/two", "two", false, 8),
        ExplorerRow("a/images", "images", true, 90)
    ).associateBy { it.path }

    private fun select(vararg paths: String) = ArchiveSelection(rows, paths.toSet())

    @Test fun singleFileSupportsOpeningAndSharing() {
        val selection = select("a/two")
        assertTrue(selection.canOpenWith)
        assertTrue(selection.canShare)
        assertEquals(rows["a/two"], selection.single)
    }

    @Test fun multiFileKeepsSharingAndCopiesOnlyInternalPaths() {
        val selection = select("a/one file", "a/two")
        assertTrue(selection.valid)
        assertNull(selection.single)
        assertTrue(selection.canShare)
        assertFalse(selection.canOpenWith)
        assertEquals(19L, selection.bytes)
        assertEquals("a/one file\na/two", selection.clipboardText(false))
        assertEquals("'a/one file' 'a/two'", selection.clipboardText(true))
    }

    @Test fun directoryAndMixedSelectionsKeepPropertiesWithoutFileActions() {
        for (selection in listOf(select("a/images"), select("a/images", "a/two"))) {
            assertTrue(selection.valid)
            assertFalse(selection.canShare)
            assertFalse(selection.canOpenWith)
            assertEquals(1, selection.folders)
            assertEquals(90L + selection.files * 8L, selection.bytes)
        }
    }

    @Test fun unresolvedSelectionsNeverEnablePartialSharing() {
        for (selection in listOf(select(), select("a/two", "missing"))) {
            assertFalse(selection.valid)
            assertFalse(selection.canShare)
            assertFalse(selection.canOpenWith)
        }
    }

    @Test fun malformedSizesCannotWrapTotals() {
        assertEquals(Long.MAX_VALUE, addEntryBytes(Long.MAX_VALUE - 1, 10))
        assertEquals(5L, addEntryBytes(5L, -1))
    }
}
