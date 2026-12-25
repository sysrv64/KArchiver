package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.FileItem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserFileRevealTest {
    private val folder = File("/storage/emulated/0/Download")
    private fun item(path: File, directory: Boolean = false) =
        FileItem(file = path, isDirectory = directory, extension = path.extension, size = 0L, lastModified = 0L)

    @Test fun refusesMissingDirectoryAndRelativeTargets() {
        val wanted = File(folder, "archive.zip")
        assertFalse(emptyList<FileItem>().hasRevealFile(wanted))
        assertFalse(listOf(item(wanted, directory = true)).hasRevealFile(wanted))
        assertFalse(listOf(item(File("/other/archive.zip"))).hasRevealFile(wanted))
        assertFalse(listOf(item(File("archive.zip"))).hasRevealFile(File("archive.zip")))
        assertTrue(listOf(item(wanted)).hasRevealFile(wanted))
    }

    @Test fun scrollUsesExactPathAndBothLazyOffsets() {
        val target = File(folder, "archive.zip")
        val reveal = BrowserFileReveal(target.absolutePath, 1)
        val rows = listOf(item(File(folder, "other.zip")), item(target))
        assertEquals(1, reveal.lazyIndex(rows, folder, false, false))
        assertEquals(2, reveal.lazyIndex(rows, folder, true, false))
        assertEquals(2, reveal.lazyIndex(rows, folder, false, true))
        assertEquals(3, reveal.lazyIndex(rows, folder, true, true))
        assertEquals(-1, reveal.lazyIndex(rows, File("/other"), true, true))
        assertEquals(-1, reveal.lazyIndex(listOf(item(target, directory = true)), folder, true, true))
    }

    @Test fun temporaryRevealCannotAdmitAnotherHiddenFileOrAnotherFolder() {
        val target = File(folder, ".secret")
        val reveal = BrowserFileReveal(target.absolutePath, 5)
        assertTrue(reveal.matches(item(target), folder))
        assertFalse(reveal.matches(item(File(folder, ".other")), folder))
        assertFalse(reveal.matches(item(target), folder.parentFile!!))
    }

    @Test fun actualTrashLocationCannotSelectARecreatedOriginal() {
        val original = File(folder, "archive.zip")
        val stored = File("/storage/emulated/0/.karchiver-trash/entry/archive.zip")
        val reveal = BrowserFileReveal(stored.absolutePath, 6)
        assertFalse(listOf(item(original)).hasRevealFile(stored))
        assertFalse(reveal.matches(item(original), folder))
        assertTrue(reveal.matches(item(stored), stored.parentFile!!))
    }

    @Test fun previousCompletionCannotClearOrConsumeANewerReveal() {
        val reveal = BrowserFileReveal(File(folder, "archive.zip").absolutePath, 7)
        assertEquals(reveal, reveal.afterCompletion(6, false))
        assertEquals(reveal, reveal.afterCompletion(6, true))
        val handled = reveal.afterCompletion(7, true)
        assertEquals(reveal.copy(pending = false), handled)
        assertEquals(handled, handled.afterCompletion(7, false))
        assertNull(reveal.afterCompletion(7, false))
    }
}
