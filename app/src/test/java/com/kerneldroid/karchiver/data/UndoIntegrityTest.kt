package com.kerneldroid.karchiver.data

import java.io.File
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UndoIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun editWithSameLengthAndTimestampPreventsUndoDeletingTheOnlyModifiedCopy() {
        val src = tmp.newFile("src").apply { writeText("a".repeat(150_000)) }
        val dst = src.copyTo(File(tmp.root, "dst"))
        val pairs = listOf(src to dst)
        assertEquals(listOf(dst), verifiedCopyTargets(pairs))
        dst.writeText("a".repeat(149_999) + "b")
        assertTrue(dst.setLastModified(src.lastModified()))
        assertTrue(runCatching { verifiedCopyTargets(pairs) }.isFailure)
        assertEquals('b', dst.readText().last())
    }

    @Test
    fun directoryContentsAddedAfterTheCopyBlockDeletionOfTheWholeBatch() {
        val src = tmp.newFolder("src")
        File(src, "inner").mkdir()
        File(src, "inner/doc").writeText("original")
        val dest = File(tmp.root, "dst")
        transactionalCopy(src, dest)
        val pairs = listOf(src to dest)
        assertEquals(listOf(dest), verifiedCopyTargets(pairs))
        val added = File(dest, "inner/new").apply { writeText("user work") }
        assertTrue(runCatching { verifiedCopyTargets(pairs) }.isFailure)
        assertEquals("user work", added.readText())
    }

    @Test
    fun missingOriginalAndCancelledVerificationLeaveTheDestinationInPlace() {
        val src = tmp.newFile("src").apply { writeText("data") }
        val dst = src.copyTo(File(tmp.root, "dst"))
        val pairs = listOf(src to dst)
        assertTrue(runCatching { verifiedCopyTargets(pairs) { true } }.exceptionOrNull() is CancellationException)
        assertTrue(src.delete())
        assertTrue(runCatching { verifiedCopyTargets(pairs) }.isFailure)
        assertEquals("data", dst.readText())
    }

    @Test
    fun undoOfEmptyFileCreationStopsOnceAnEditorHasWrittenAnything() {
        val created = tmp.newFile("note")
        assertTrue(isStillEmptyFile(created))
        created.writeText("new content")
        assertFalse(isStillEmptyFile(created))
        assertFalse(isStillEmptyFile(tmp.newFolder("folder")))
    }

    @Test
    fun preflightNeverConsumesTheFirstSourceIfAnotherIsMissing() {
        val cache = tmp.newFolder("cache")
        val first = tmp.newFile("a").apply { writeText("keep") }
        val missing = File(tmp.root, "missing")
        assertNull(UndoStaging.stage(cache, listOf(first, missing)) { true })
        assertEquals("keep", first.readText())
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test
    fun cancellingAStagingBatchRollsBackEarlierMoves() {
        val cache = tmp.newFolder("cache")
        val files = List(3) { index -> tmp.newFile("$index").apply { writeText("$index") } }
        val result = runCatching {
            UndoStaging.stage(cache, files, isCancelled = { !files.first().exists() }) { true }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("0", "1", "2"), files.map { it.readText() })
    }

    @Test
    fun startupMaintenanceLeavesCurrentUndoEntriesAloneAndRetiresOlderSessions() {
        val cache = tmp.newFolder("cache")
        val prior = File(cache, "undo-delete/older/payload")
        prior.parentFile!!.mkdirs()
        prior.writeText("old")
        val files = List(2) { File(tmp.newFolder("source-$it"), "item").apply { writeText(parentFile!!.name) } }
        val staged = requireNotNull(UndoStaging.stage(cache, files) { true })
        assertTrue(files.none { it.exists() })
        UndoStaging.cleanupPreviousSessions(cache)
        assertFalse(prior.exists())
        assertEquals(listOf("source-0", "source-1"), staged.map { File(it.stagedPath).readText() })
        UndoStaging.restore(staged)
        assertEquals(listOf("source-0", "source-1"), files.map { it.readText() })
    }
}
