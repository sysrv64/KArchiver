package com.kerneldroid.karchiver.data

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextFileIoTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun saveAsDoesNotReplaceAFileThatArrivedWhileWriting() {
        val target = File(tmp.root, "note")
        val result = runCatching {
            commitTextFile(target, overwrite = false) { part ->
                part.writeText("draft")
                target.writeText("received")
            }
        }
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("received", target.readText())
        assertEquals(listOf("note"), tmp.root.list()!!.toList())
    }

    @Test
    fun ordinarySaveNoticesAnotherWritersEditDuringStaging() {
        val target = tmp.newFile("note").apply { writeText("earlier") }
        val result = runCatching {
            commitTextFile(target, overwrite = true) { part ->
                part.writeText("my draft")
                target.writeText("different changes")
            }
        }
        assertTrue(result.exceptionOrNull() is TransferSourceChangedException)
        assertEquals("different changes", target.readText())
        assertEquals(listOf("note"), tmp.root.list()!!.toList())
    }

    @Test
    fun partialOutputFailureKeepsCurrentDocumentAndCleansStagingArea() {
        val target = tmp.newFile("notes.txt").apply { writeText("last known good") }
        val result = runCatching {
            commitTextFile(target, overwrite = true) { part ->
                part.writeText("partial")
                throw IOException("storage full")
            }
        }
        assertEquals("storage full", result.exceptionOrNull()?.message)
        assertEquals("last known good", target.readText())
        assertEquals(listOf("notes.txt"), tmp.root.list()!!.toList())
    }

    @Test
    fun validLongFileSupportsCreateAndReplaceWithoutTemporaryNameOverflow() {
        val target = File(tmp.root, "x".repeat(251) + ".txt")
        commitTextFile(target, overwrite = false) { it.writeText("first") }
        assertEquals("first", target.readText())
        commitTextFile(target, overwrite = true) { it.writeText("next") }
        assertEquals("next", target.readText())
        assertEquals(1, tmp.root.list()!!.size)
    }

    @Test
    fun overwriteConfirmationCannotTurnAFolderIntoAnEmptyFile() {
        val target = tmp.newFolder("folder")
        val result = runCatching { commitTextFile(target, true) { it.writeText("") } }
        assertTrue(result.isFailure)
        assertTrue(target.isDirectory)
    }

    @Test
    fun savePickerDifferentiatesUnavailableAndLegitimatelyEmptyFolders() = runBlocking {
        val emptyDir = tmp.newFolder("empty")
        val missing = File(tmp.root, "missing")
        assertTrue(listSaveDirectory(emptyDir) { error("Unexpected fallback") }.isEmpty())
        assertTrue(listSaveDirectory(missing) { emptyList() }.isEmpty())
        assertTrue(runCatching { listSaveDirectory(missing) { null } }.exceptionOrNull() is IOException)
        assertFalse(missing.exists())
        File(emptyDir, "two.txt").createNewFile()
        File(emptyDir, "z-folder").mkdir()
        File(emptyDir, "One.txt").createNewFile()
        assertEquals(listOf("z-folder", "One.txt", "two.txt"), listSaveDirectory(emptyDir) { null }.map { it.name })
    }

    @Test
    fun readBoundaryAllowsExactlyTwoMiBAndRejectsOneByteOver() {
        val bytes = ByteArray(MAX_TEXT_BYTES.toInt()) { it.toByte() }
        assertArrayEquals(bytes, readBoundedText(bytes.inputStream(), MAX_TEXT_BYTES))
        assertTrue(runCatching { readBoundedText((bytes + 0.toByte()).inputStream()) }.isFailure)
        assertTrue(runCatching { checkTextSize(MAX_TEXT_BYTES + 1) }.isFailure)
        assertArrayEquals(ByteArray(0), readBoundedText(ByteArray(0).inputStream(), 0))
    }

    @Test
    fun faultyOrTruncatedProviderDoesNotOpenAPartialDraft() {
        val input = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertTrue(runCatching { readBoundedText(input) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { readBoundedText("cut".byteInputStream(), 20L) }
            .exceptionOrNull() is TransferLengthException)
        assertArrayEquals("pipe".toByteArray(), readBoundedText("pipe".byteInputStream(), -1))
    }
}
