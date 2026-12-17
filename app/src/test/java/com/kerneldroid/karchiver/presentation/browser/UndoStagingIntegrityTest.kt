package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.StagedDeleteItem
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UndoStagingIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val history = UndoRedoManager()
    private fun staged(name: String, original: File): StagedDeleteItem {
        val source = File(tmp.newFolder("staged-$name"), name).apply { writeText(name) }
        return StagedDeleteItem(original.path, source.path)
    }

    @Test
    fun occupiedOriginalStopsWholeRestoreBeforeStagingIsConsumed() = runBlocking {
        val conflict = tmp.newFile("occupied").apply { writeText("keep newer") }
        val clear = File(tmp.root, "free")
        val items = listOf(staged("a", conflict), staged("b", clear))
        assertTrue(history.restoreStagedDelete(items).isFailure)
        assertEquals("keep newer", conflict.readText())
        assertFalse(clear.exists())
        assertEquals(listOf("a", "b"), items.map { File(it.stagedPath).readText() })
        assertTrue(conflict.delete())
        history.restoreStagedDelete(items).getOrThrow()
        assertEquals("a", conflict.readText())
        assertEquals("b", clear.readText())
    }

    @Test
    fun failureInSecondMoveRollsBackAlreadyRestoredFiles() = runBlocking {
        val blockedParent = tmp.newFile("not-a-folder")
        val clear = File(tmp.root, "clear")
        val items = listOf(staged("a", File(blockedParent, "a")), staged("b", clear))
        assertTrue(history.restoreStagedDelete(items).isFailure)
        assertFalse(clear.exists())
        assertEquals(listOf("a", "b"), items.map { File(it.stagedPath).readText() })
    }

    @Test
    fun missingCacheFileDoesNotConsumeOtherRecoverableItems() = runBlocking {
        val clear = File(tmp.root, "clear")
        val items = listOf(staged("missing", File(tmp.root, "one")), staged("kept", clear))
        assertTrue(File(items.first().stagedPath).delete())
        assertTrue(history.restoreStagedDelete(items).isFailure)
        assertFalse(clear.exists())
        assertEquals("kept", File(items.last().stagedPath).readText())
    }
}
