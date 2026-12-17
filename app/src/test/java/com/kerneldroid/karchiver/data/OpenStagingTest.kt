package com.kerneldroid.karchiver.data

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenStagingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun sameNamedDocumentsRemainIndependentlyReadableUntilHandoff() = runBlocking {
        val cache = tmp.newFolder("cache")
        val repo = FileSystemRepository().apply { tempDir = cache }
        val a = File(tmp.newFolder("one"), "doc.txt").apply { writeText("first") }
        val b = File(tmp.newFolder("two"), "doc.txt").apply { writeText("second") }
        val first = repo.stageForOpen(a).getOrThrow()
        val second = repo.stageForOpen(b).getOrThrow()
        assertFalse(first == second)
        assertEquals("doc.txt", first.name)
        assertEquals("doc.txt", second.name)
        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
    }

    @Test
    fun failedRestagingDoesNotDeletePriorSuccessfulShare() = runBlocking {
        val cache = tmp.newFolder("cache")
        val repo = FileSystemRepository().apply { tempDir = cache }
        val file = File(tmp.newFolder("one"), "doc.txt").apply { writeText("original") }
        val staged = repo.stageForOpen(file).getOrThrow()
        assertTrue(file.delete())
        assertTrue(repo.stageForOpen(file).isFailure)
        assertEquals("original", staged.readText())
        assertEquals(1, File(cache, "open").list()!!.size)
    }

    @Test
    fun manySelectedFilesDoNotInvalidateFirstShareWhileReaderOpens() = runBlocking {
        val cache = tmp.newFolder("cache")
        val repo = FileSystemRepository().apply { tempDir = cache }
        val dir = tmp.newFolder("src")
        val shares = List(43) { index ->
            val src = File(dir, "doc-$index.txt").apply { writeText("$index") }
            repo.stageForOpen(src).getOrThrow()
        }
        shares.forEachIndexed { index, staged -> assertEquals("$index", staged.readText()) }
    }
}
