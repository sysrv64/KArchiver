package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileOperationEdgeTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val repo = FileSystemRepository()

    @Test
    fun deniedStatDoesNotMeanMissing() {
        for (reason in listOf("EACCES", "EPERM")) {
            val issue = classifyDirectoryAccessIssue(
                "/storage/emulated/0/Photos",
                DirectoryOsProbe(false, false, errnoName = reason), "off",
                ElevatedScopes(), null, true, false
            )
            assertEquals(DirectoryAccessReason.POSIX_PERMISSION_DENIED, issue.reason)
        }
    }

    @Test
    fun failedBatchRestoresWhitespaceExactly() = runBlocking {
        val original = tmp.newFile(" report.txt ").apply { writeText("source") }
        val missing = File(tmp.root, "missing.txt")
        val result = repo.twoPhaseBatchRename(
            listOf(original to File(tmp.root, "first.txt"), missing to File(tmp.root, "second.txt"))
        )
        assertTrue(result.isFailure)
        assertEquals(listOf(" report.txt "), tmp.root.list()!!.toList())
        assertEquals("source", original.readText())
    }

    @Test
    fun undoDestinationUsesRecordedSpellingNotInputFieldNormalization() = runBlocking {
        val current = tmp.newFile("renamed.csv").apply { writeText("data") }
        val previous = File(tmp.root, " original.csv ")
        val reversed = repo.twoPhaseBatchRename(listOf(current to previous)).getOrThrow()
        assertEquals(previous, reversed.single().second)
        assertEquals("data", previous.readText())
    }

    @Test
    fun exceptionDuringSecondLegOfCaseRenameRestoresOriginal() = runBlocking {
        val original = tmp.newFile("notes").apply { writeText("data") }
        val target = File(tmp.root, "Notes")
        val staged = File(tmp.root, "temporary")
        val result = runCatching {
            repo.twoPhaseRename(original, target, staged) { from, to ->
                if (to == target) throw IOException("volume changed")
                from.renameTo(to)
            }
        }
        assertTrue(result.isFailure || result.getOrNull() == false)
        assertTrue(original.isFile)
        assertEquals("data", original.readText())
        assertFalse(staged.exists())
    }

    @Test
    fun oneMediaEntryMeansOnePathEvenForAnIndividualFile() {
        val file = tmp.newFile("report.zip")
        assertEquals(listOf(file.absolutePath), MediaScanHelper.collectScanPaths(file, 1))
    }

    @Test
    fun mediaScanDoesNotChaseALinkToAFile() {
        val file = tmp.newFile("photo.jpg")
        val link = File(tmp.root, "shortcut.jpg")
        java.nio.file.Files.createSymbolicLink(link.toPath(), file.toPath())
        assertTrue(MediaScanHelper.collectScanPaths(link).isEmpty())
    }

    @Test
    fun cancelAfterPublishingOneLegOfASwapRestoresBothNames() = runBlocking {
        val a = tmp.newFile("a.txt").apply { writeText("A") }
        val b = tmp.newFile("b.txt").apply { writeText("B") }
        var steps = 0
        val job = launch {
            val caller = currentCoroutineContext().job
            performRenameBatch(listOf(a to b, b to a)) { from, name ->
                val target = File(tmp.root, name)
                assertTrue(moveToVacantSibling(from, target))
                if (++steps == 3) caller.cancel()
                target
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("A", a.readText())
        assertEquals("B", b.readText())
        assertEquals(2, tmp.root.list()!!.size)
    }

    @Test
    fun duplicateTargetIsRejectedBeforeAnyMove() = runBlocking {
        val a = tmp.newFile("a.txt")
        val b = tmp.newFile("b.txt")
        val target = File(tmp.root, "same.txt")
        var moves = 0
        val result = runCatching {
            performRenameBatch(listOf(a to target, b to target)) { _, _ ->
                moves++
                target
            }
        }
        assertTrue(result.isFailure)
        assertEquals(0, moves)
    }
}
