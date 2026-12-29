package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.ElevatedEntry
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
        try {
            val lower = File(dir, "temp.txt").apply { writeText("lower") }
            val upper = File(dir, "TEMP.TXT")
            // Do not overwrite the source or silently pass on a case-insensitive host.
            assumeTrue("Requires a case-sensitive filesystem", upper.createNewFile())
            upper.writeText("upper")

            val repo = FileSystemRepository()
            for ((source, target) in listOf(lower to upper, upper to lower)) {
                val result = repo.renameFile(source, target.name)
                assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
                assertEquals("lower", lower.readText())
                assertEquals("upper", upper.readText())
                assertEquals(setOf("temp.txt", "TEMP.TXT"), dir.listFiles()!!.map { it.name }.toSet())
            }
        } finally {
            dir.deleteRecursively()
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

    @Test
    fun renameRejectsElevatedDestinationCollision() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "source.txt")
        val target = File(dir, "existing.txt")
        var renameCalled = false
        val fakeElevated = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = listOf(src, target)
            override suspend fun deleteRecursively(targets: List<File>): Boolean = false
            override suspend fun mkdirs(dir: File): Boolean = false
            override suspend fun chmod(path: File, mode: Int): Boolean = false
            override suspend fun rename(src: File, dst: File): Boolean {
                renameCalled = true
                return true
            }
            override suspend fun stat(path: String): ElevatedEntry? {
                return if (path == target.absolutePath) {
                    ElevatedEntry(target, isDirectory = false, size = 10L, modified = 0L, mode = 0x1A4)
                } else {
                    null
                }
            }
        }

        val result = FileSystemRepository().renameFile(src, "existing.txt", elevated = fakeElevated)
        assertTrue(result.isFailure)
        assertFalse("elevated.rename must not be called when destination exists", renameCalled)
    }

    @Test
    fun renameRejectsCollisionWithBrokenSymlink() = runBlocking {
        val dir = tempDir()
        val src = File(dir, "a.txt").apply { writeText("A") }
        val brokenLink = File(dir, "b.txt")
        Files.createSymbolicLink(brokenLink.toPath(), File(dir, "does-not-exist").toPath())

        val result = FileSystemRepository().renameFile(src, "b.txt")
        assertTrue(result.isFailure)
        assertTrue(src.exists())
        assertTrue(Files.isSymbolicLink(brokenLink.toPath()))
    }
}
