package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileRenameTest {

    private fun tempDir(): File = Files.createTempDirectory("karchiver-rename-test").toFile()

    @Test
    fun normalRenameMovesFileAndPreservesContent() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "doc.txt").apply { writeText("hello") }
        val result = FileSystemRepository().renameFile(src, "renamed.txt")
        assertTrue(result.isSuccess)
        val target = result.getOrThrow()
        assertEquals("renamed.txt", target.name)
        assertTrue(target.exists())
        assertFalse(src.exists())
        assertEquals("hello", target.readText())
    }

    @Test
    fun caseOnlyRenameSucceedsAndPreservesContent() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "doc.txt").apply { writeText("case-only-body") }
        val result = FileSystemRepository().renameFile(src, "Doc.txt")
        assertTrue(result.isSuccess)
        val target = result.getOrThrow()
        assertEquals("Doc.txt", target.name)
        assertTrue(target.exists())
        assertEquals("case-only-body", target.readText())
        val names = dir.listFiles()?.map { it.name }.orEmpty()
        assertEquals(listOf("Doc.txt"), names)
    }

    @Test
    fun sameExactNameIsNoOp() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "same.txt").apply { writeText("stay") }
        val result = FileSystemRepository().renameFile(src, "same.txt")
        assertTrue(result.isSuccess)
        assertEquals(src.absolutePath, result.getOrThrow().absolutePath)
        assertEquals("stay", src.readText())
    }

    @Test
    fun renameRejectsCollisionWithDistinctFile() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "a.txt").apply { writeText("A") }
        val existing = File(dir, "b.txt").apply { writeText("B") }
        val result = FileSystemRepository().renameFile(src, "b.txt")
        assertTrue(result.isFailure)
        assertEquals("A", src.readText())
        assertEquals("B", existing.readText())
    }

    @Test
    fun renameRejectsDistinctFileWithDifferentCaseOnCaseSensitiveFs() = runBlocking {
        val dir = tempDir()
        val lower = File(dir, "doc.txt").apply { writeText("lower") }
        val upper = File(dir, "Doc.txt").apply { writeText("upper") }
        // Only run collision assertion if the host filesystem actually created two distinct files
        if (!Files.isSameFile(lower.toPath(), upper.toPath())) {
            val result = FileSystemRepository().renameFile(lower, "Doc.txt")
            assertTrue(result.isFailure)
            assertEquals("lower", lower.readText())
            assertEquals("upper", upper.readText())
        }
    }

    @Test
    fun renameRejectsEmptyAndSlashNames() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "a.txt").apply { writeText("x") }
        val repo = FileSystemRepository()
        assertTrue(repo.renameFile(src, "   ").isFailure)
        assertTrue(repo.renameFile(src, "sub/a.txt").isFailure)
        assertTrue(src.exists())
    }

    @Test
    fun twoPhaseRenameRollsBackWhenSecondStepFails() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "doc.txt").apply { writeText("precious") }
        val target = File(dir, "Doc.txt")
        val tmp = File(dir, ".karchiver_rename_test_tmp")
        val moves = mutableListOf<Pair<String, String>>()

        val ok = FileSystemRepository().twoPhaseRename(src, target, tmp) { from, to ->
            moves.add(from.name to to.name)
            if (from == tmp && to == target) {
                false // simulate failure on phase 2
            } else {
                from.renameTo(to)
            }
        }

        assertFalse(ok)
        assertEquals(
            listOf(
                "doc.txt" to ".karchiver_rename_test_tmp",
                ".karchiver_rename_test_tmp" to "Doc.txt",
                ".karchiver_rename_test_tmp" to "doc.txt"
            ),
            moves
        )
        assertTrue("Original file must be restored after rollback", src.exists())
        assertFalse("Temp sibling must not be left behind", tmp.exists())
        assertEquals("precious", src.readText())
    }
}
