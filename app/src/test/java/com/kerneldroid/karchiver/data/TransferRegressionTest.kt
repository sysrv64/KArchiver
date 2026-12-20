package com.kerneldroid.karchiver.data

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferRegressionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun movingTwoSearchResultsWithSameNameKeepsBothPayloads() = runBlocking {
        val files = listOf("first", "second").map {
            File(tmp.newFolder(it), "report.txt").apply { writeText(it) }
        }
        val dest = tmp.newFolder("out")
        FileSystemRepository().cut(files, dest).getOrThrow()
        assertEquals(setOf("first", "second"), dest.listFiles()!!.map { it.readText() }.toSet())
        assertTrue(files.none { it.exists() })
    }

    @Test
    fun alreadySelectedDestinationSurvivesMoveFromAnotherFolder() = runBlocking {
        val incoming = File(tmp.newFolder("source"), "same.txt").apply { writeText("incoming") }
        val dest = tmp.newFolder("destination")
        val resident = File(dest, "same.txt").apply { writeText("resident") }
        FileSystemRepository().cut(listOf(incoming, resident), dest).getOrThrow()
        assertEquals("resident", resident.readText())
        assertEquals("incoming", File(dest, "same (1).txt").readText())
    }

    @Test
    fun generatedSuffixDoesNotStealAnotherSelectedFilesName() {
        val files = listOf(File("a/n.txt"), File("b/n.txt"), File("a/n (1).txt"))
        assertEquals(
            listOf("n.txt", "n (2).txt", "n (1).txt"),
            buildCopyPlan(files, emptySet(), ConflictPolicy.KEEP_BOTH).map { it.destName }
        )
    }

    @Test
    fun conflictDialogIncludesBatchDuplicatesIgnoringCase() {
        assertEquals(listOf("Doc.txt"), conflictsAmong(emptySet(), listOf("doc.txt", "Doc.txt", "x")))
    }

    @Test
    fun replaceNeverReusesDestinationWithinBatch() {
        val sources = listOf("report.txt", "REPORT.txt", "other.txt").mapIndexed { i, name -> File("/$i/$name") }
        val names = buildCopyPlan(sources, setOf("report.txt", "report (1).txt"), ConflictPolicy.REPLACE)
        assertEquals(listOf("report.txt", "REPORT (2).txt", "other.txt"), names.map { it.destName })
        assertEquals(listOf("other.txt"),
            buildCopyPlan(sources, setOf("report.txt"), ConflictPolicy.SKIP).map { it.destName })
    }

    @Test
    fun keepBothDoesNotReturnOccupiedNameAfterOldSuffixLimit() {
        val names = (1..9998).mapTo(mutableSetOf("doc.txt")) { "doc ($it).txt" }
        assertEquals("doc (9999).txt", uniqueName("doc.txt", names))
    }

    @Test
    fun nestedCopyPreservesFileAndDirectoryTimes() {
        val source = tmp.newFolder("source")
        val folder = File(source, "folder").apply { mkdir() }
        val file = File(folder, "note.txt").apply { writeText("payload") }
        assertTrue(file.setLastModified(1_500_000_000_000L))
        assertTrue(folder.setLastModified(1_600_000_000_000L))
        assertTrue(source.setLastModified(1_700_000_000_000L))
        val dest = File(tmp.root, "out")
        transactionalCopy(source, dest)
        assertEquals(file.lastModified(), File(dest, "folder/note.txt").lastModified())
        assertEquals(folder.lastModified(), File(dest, "folder").lastModified())
        assertEquals(source.lastModified(), dest.lastModified())
    }

    @Test
    fun cancellingOnFinalChunkBeforeCommitLeavesOriginalUntouched() = runBlocking {
        val source = File(tmp.newFolder("source"), "note.txt").apply { writeText("new contents") }
        val dest = tmp.newFolder("out")
        val target = File(dest, source.name).apply { writeText("original") }
        var cancelled = false
        val result = FileSystemRepository().copy(
            listOf(source), dest, isCancelled = { cancelled },
            onProgress = { done, total -> if (done == total && total > 0) cancelled = true }
        )
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals("original", target.readText())
        assertEquals("new contents", source.readText())
        assertEquals(listOf("note.txt"), dest.list()!!.toList())
    }
}
