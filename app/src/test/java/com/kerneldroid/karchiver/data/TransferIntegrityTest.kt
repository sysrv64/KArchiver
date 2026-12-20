package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val repo = FileSystemRepository()

    @Test
    fun copyAndReplaceAcceptLegalLongUtf8FilesAndDirectories() = runBlocking {
        val dir = tmp.newFolder("src")
        val dest = tmp.newFolder("dest")
        val file = File(dir, "пр".repeat(60) + ".txt").apply { writeText("new") }
        val folder = File(dir, "z".repeat(248)).apply { mkdir() }
        File(folder, "child").writeText("child")
        File(dest, file.name).writeText("old")
        File(dest, folder.name).mkdir()
        repo.copy(listOf(file, folder), dest).getOrThrow()
        assertEquals("new", File(dest, file.name).readText())
        assertEquals("child", File(dest, folder.name + "/child").readText())
        assertEquals(setOf(file.name, folder.name), dest.list()!!.toSet())
    }

    @Test
    fun keepBothSuffixFitsUtf8BudgetWithoutSplittingSupplementaryCodePoints() = runBlocking {
        val dir = tmp.newFolder("src")
        val dest = tmp.newFolder("dest")
        val name = "🌿".repeat(62) + "xyz.txt"
        val file = File(dir, name).apply { writeText("incoming") }
        File(dest, name).writeText("resident")
        repo.copy(listOf(file), dest, policy = ConflictPolicy.KEEP_BOTH).getOrThrow()
        val fresh = dest.listFiles()!!.single { it.name != name }
        assertTrue(fresh.name.endsWith(" (1).txt"))
        assertTrue(fresh.name.toByteArray().size <= 255)
        assertFalse('?' in fresh.name || '\uFFFD' in fresh.name)
        assertEquals("incoming", fresh.readText())
        assertEquals("resident", File(dest, name).readText())
    }

    @Test
    fun copyCannotReplaceAnAncestorContainingItsSource() = runBlocking {
        val dest = tmp.newFolder("dest")
        val sub = File(dest, "photos").apply { mkdir() }
        val source = File(sub, "photos").apply { writeText("new") }
        val other = File(sub, "family.txt").apply { writeText("retain") }
        assertTrue(repo.copy(listOf(source), dest).isFailure)
        assertEquals("new", source.readText())
        assertEquals("retain", other.readText())
    }

    @Test
    fun movingASelectionThatOverwritesAnotherSourceParentFailsBeforeAnyWrite() = runBlocking {
        val dest = tmp.newFolder("dest")
        val sub = File(dest, "book").apply { mkdir() }
        val chapter = File(sub, "chapter").apply { writeText("part I") }
        val replacement = File(tmp.newFolder("second"), "book").apply { writeText("part II") }
        assertTrue(repo.cut(listOf(chapter, replacement), dest).isFailure)
        assertEquals("part I", chapter.readText())
        assertEquals("part II", replacement.readText())
        assertFalse(File(dest, "chapter").exists())
    }

    @Test
    fun overlappingCutSelectionIsRejectedBeforePartialMoveInEitherOrder() = runBlocking {
        val dir = tmp.newFolder("source")
        val file = File(dir, "child").apply { writeText("value") }
        val dest = tmp.newFolder("dest")
        for (files in listOf(listOf(dir, file), listOf(file, dir))) {
            assertTrue(repo.cut(files, dest).isFailure)
            assertEquals("value", file.readText())
            assertTrue(dest.list()!!.isEmpty())
        }
    }

    @Test
    fun newlyArrivedConflictDoesNotOverwriteOrPartiallyMoveTheBatch() = runBlocking {
        val dir = tmp.newFolder("src")
        val a = File(dir, "a").apply { writeText("a") }
        val b = File(dir, "b").apply { writeText("b") }
        val dest = tmp.newFolder("dest")
        val resident = File(dest, "b").apply { writeText("arrived after prompt") }
        for (policy in ConflictPolicy.entries) {
            val r = repo.cut(listOf(a, b), dest, policy, existingNames = emptySet())
            assertTrue(r.exceptionOrNull() is FileAlreadyExistsException)
            assertEquals("arrived after prompt", resident.readText())
            assertEquals("a", a.readText())
            assertEquals("b", b.readText())
            assertFalse(File(dest, "a").exists())
        }
    }

    @Test
    fun newConflictDuringStagingDoesNotReplaceConcurrentFileOrLeaveTemps() = runBlocking {
        val source = File(tmp.newFolder("src"), "map").apply { writeBytes(ByteArray(100_000)) }
        val dest = tmp.newFolder("dest")
        val concurrent = File(dest, source.name)
        val result = repo.copy(listOf(source), dest, policy = ConflictPolicy.KEEP_BOTH,
            onProgress = { done, _ -> if (done > 0 && !concurrent.exists()) concurrent.writeText("new arrival") })
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("new arrival", concurrent.readText())
        assertEquals(listOf("map"), dest.list()!!.toList())
    }

    @Test
    fun changedSourceDuringTransferDoesNotPublishMixedContents() = runBlocking {
        val source = File(tmp.newFolder("src"), "notes").apply { writeBytes(ByteArray(165_000)) }
        val dest = tmp.newFolder("dest")
        val prior = File(dest, source.name).apply { writeText("original") }
        var edited = false
        val result = repo.copy(listOf(source), dest,
            onProgress = { done, _ ->
                if (done > 0 && !edited) {
                    source.writeText("new edition")
                    edited = true
                }
            })
        assertTrue(edited)
        assertTrue(result.isFailure)
        assertEquals("original", prior.readText())
        assertEquals("new edition", source.readText())
        assertEquals(listOf("notes"), dest.list()!!.toList())
    }
}
