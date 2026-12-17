package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompressionPreflightTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun refusesTheNormalizedOutputAsASourceBeforeInvokingNativeCode() = runBlocking {
        val source = tmp.newFile("notes.zip").apply { writeText("draft") }
        val result = FileSystemRepository().compress(listOf(source), File(tmp.root, "notes.7z"))
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("draft", source.readText())
    }

    @Test
    fun rejectsAnInputAliasBeforeStaging() = runBlocking {
        val source = tmp.newFile("notes").apply { writeText("draft") }
        val alias = File(tmp.root, "notes.zip")
        Files.createLink(alias.toPath(), source.toPath())
        val result = FileSystemRepository().compress(listOf(source), alias)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("draft", alias.readText())
    }

    @Test
    fun selectedSplitPartCannotBeOverwrittenByTheResult() = runBlocking {
        val source = tmp.newFile("notes.zip.001").apply { writeText("draft") }
        val result = FileSystemRepository().compress(
            listOf(source), File(tmp.root, "notes.zip"), splitSizeBytes = 65536L
        )
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("draft", source.readText())
    }

    @Test
    fun cancelledCompressionNeverStartsANativeJob() = runBlocking {
        val id = TaskManager.create(TaskKind.COMPRESS, "test", "cancelled")
        try {
            TaskManager.markCancelled(id)
            val source = tmp.newFile("source")
            val out = File(tmp.root, "test.zip")
            val result = FileSystemRepository().compress(listOf(source), out, taskId = id)
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse(out.exists())
        } finally {
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            TaskManager.remove(id)
        }
    }

    @Test
    fun cancelledExtractionNeverCreatesItsDirectory() = runBlocking {
        val id = TaskManager.create(TaskKind.EXTRACT, "test", "cancelled")
        try {
            TaskManager.markCancelled(id)
            val dest = File(tmp.root, "new")
            val result = FileSystemRepository().extract(tmp.newFile("source.zip"), dest, taskId = id)
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse(dest.exists())
        } finally {
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            TaskManager.remove(id)
        }
    }

    @Test
    fun equalBasenamesAreIsolatedAndOriginalNamesPreservedInStaging() {
        val first = File(archiveInputDir(tmp.root, 0), "draft.zip").apply { writeText("first") }
        val second = File(archiveInputDir(tmp.root, 1), "draft.zip").apply { writeText("second") }
        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
        assertEquals(first.name, second.name)
        assertTrue(runCatching { archiveInputDir(tmp.root, 0) }.isFailure)
    }

    @Test
    fun numberedNotesDoNotCountAsSplitVolumes() {
        val source = tmp.newFile("notes.zip.2026")
        val dest = File(tmp.root, "notes.zip")
        validateCompressionInputs(listOf(source), dest, splitZip = true)
        validateCompressionInputs(listOf(tmp.newFile("notes.zip.101")), dest, splitZip = true)
        validateCompressionInputs(listOf(tmp.newFile("notes.zip.001")), dest, splitZip = false)
    }
}
