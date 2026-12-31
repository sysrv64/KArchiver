package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveExplorerBackTest {
    private fun explorer() = ArchiveExplorerViewModel(
        archive = File("/tmp/preview-back-test.zip"),
        initialListing = PreviewListing(
            entries = listOf(
                PreviewEntry("outer/inner/readme.txt", 17, false, false),
                PreviewEntry("root.txt", 4, false, false)
            ),
            encrypted = false
        )
    )

    @Test fun selectionThenEachParentThenClose() {
        val vm = explorer()
        vm.openDir("outer/")
        vm.openDir("outer/inner/")
        vm.toggleSelect("outer/inner/readme.txt")
        assertTrue(vm.consumePreviewBack())
        assertEquals("outer/inner/", vm.state.value.insidePath)
        assertTrue(vm.state.value.selected.isEmpty())
        assertTrue(vm.consumePreviewBack())
        assertEquals("outer/", vm.state.value.insidePath)
        assertTrue(vm.consumePreviewBack())
        assertEquals("", vm.state.value.insidePath)
        assertFalse(vm.consumePreviewBack())
    }

    @Test fun rootSelectionDoesNotClosePreview() {
        val vm = explorer()
        vm.toggleSelect("root.txt")
        assertTrue(vm.consumePreviewBack())
        assertTrue(vm.state.value.selected.isEmpty())
        assertEquals("", vm.state.value.insidePath)
        assertFalse(vm.consumePreviewBack())
    }
}
