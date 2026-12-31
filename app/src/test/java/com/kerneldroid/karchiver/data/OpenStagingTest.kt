package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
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
        assertTrue(ShareStaging.contains(cache, first))
        assertTrue(ShareStaging.contains(cache, second))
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
        assertEquals(1, ShareStaging.root(cache).list()!!.size)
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

    @Test
    fun shareStagingExposesOnlyItsOwnRequestsAndExpiresIndependently() {
        val cache = tmp.newFolder("isolated")
        val internal = File(cache, "preview.txt").apply { writeText("private") }
        val old = ShareStaging.createRequest(cache)
        val live = ShareStaging.createRequest(cache)
        val oldFile = File(old, "sample.txt").apply { writeText("old") }
        val liveFile = File(live, "sample.txt").apply { writeText("live") }
        assertFalse(ShareStaging.contains(cache, internal))
        assertFalse(ShareStaging.contains(cache, ShareStaging.root(cache)))
        assertTrue(ShareStaging.contains(cache, oldFile))
        assertTrue(old.setLastModified(10_000))
        ShareStaging.cleanup(cache, 10_001)
        assertFalse(old.exists())
        assertEquals("live", liveFile.readText())
        ShareStaging.discard(cache, internal)
        assertEquals("private", internal.readText())
        ShareStaging.discard(cache, liveFile)
        assertFalse(live.exists())
    }

    @Test
    fun stagingRejectsSymlinkSourceAndReplacedStagingRoot() = runBlocking {
        val cache = tmp.newFolder("link-cache")
        val source = tmp.newFile("original.txt").apply { writeText("private fixture") }
        val symlink = File(tmp.root, "link.txt")
        Files.createSymbolicLink(symlink.toPath(), source.toPath())
        val repo = FileSystemRepository().apply { tempDir = cache }
        assertTrue(repo.stageForOpen(symlink).isFailure)
        assertEquals("private fixture", source.readText())
        assertTrue(ShareStaging.root(cache).delete())
        val privateDir = tmp.newFolder("non-share")
        Files.createSymbolicLink(ShareStaging.root(cache).toPath(), privateDir.toPath())
        assertFalse(ShareStaging.contains(cache, File(privateDir, "data.txt")))
        assertTrue(repo.stageForOpen(source).isFailure)
        assertTrue(privateDir.listFiles()!!.isEmpty())
    }
}
