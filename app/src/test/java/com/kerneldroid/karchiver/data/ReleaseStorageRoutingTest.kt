package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseStorageRoutingTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Model a broker whose ordinary copy is explicitly permitted to overwrite. */
    private class ReplacingBroker : ElevatedFS {
        val copyTargets = mutableListOf<File>()
        var mkdirCalls = 0
        var renameCalls = 0
        var deleteCalls = 0
        override suspend fun listFiles(dir: File): List<File>? = null
        override suspend fun mkdirs(dir: File): Boolean { mkdirCalls++; return true }
        override suspend fun chmod(path: File, mode: Int) = false
        override suspend fun rename(src: File, dst: File): Boolean {
            renameCalls++
            return false
        }
        override suspend fun deleteRecursively(targets: List<File>): Boolean {
            deleteCalls++
            return false
        }
        override suspend fun copyInto(src: File, dst: File): Boolean {
            copyTargets += dst
            File(src.path).copyTo(dst, overwrite = true)
            return true
        }
    }

    @Test fun staleLocalDirectoryMetadataDoesNotSuppressListing() = runBlocking {
        val directory = tmp.newFolder("destination")
        val child = File(directory, "existing.zip").apply { writeText("resident") }
        // The listing provider is readable even when its directory stat is unavailable.
        val facade = object : File(directory.path) {
            override fun isDirectory(): Boolean = false
            override fun listFiles(): Array<File> = arrayOf(child)
        }
        assertEquals(setOf("existing.zip"), FileSystemRepository().listNames(facade))
    }

    @Test fun preferredSafOpenNeverFallsThroughToAnUnrequestedFacade() = runBlocking {
        val calls = mutableListOf<String>()
        val result = stageOpenThroughAuthorizedRoute(true, true,
            { calls += "local"; true }, { calls += "saf"; false }, { calls += "elevated"; true })
        assertFalse(result)
        assertEquals(listOf("saf"), calls)
    }

    @Test fun inaccessibleLocalDocumentUsesExistingGrantBeforeElevation() = runBlocking {
        val calls = mutableListOf<String>()
        val result = stageOpenThroughAuthorizedRoute(false, false,
            { calls += "local"; false }, { calls += "saf"; true }, { calls += "elevated"; true })
        assertTrue(result)
        assertEquals(listOf("saf"), calls)
    }

    @Test fun ordinaryReadableFileStillUsesLocalPath() = runBlocking {
        val calls = mutableListOf<String>()
        assertTrue(stageOpenThroughAuthorizedRoute(false, true,
            { calls += "local"; true }, { calls += "saf"; true }, { calls += "elevated"; true }))
        assertEquals(listOf("local"), calls)
    }

    @Test fun unapprovedPrivilegedTargetNeverReachesReplacingOrMovingBroker() = runBlocking {
        val root = tmp.newFolder("protected")
        val destination = object : File(root.path) {
            override fun canWrite() = false
        }
        val source = File(tmp.newFolder("src"), "new.txt").apply { writeText("incoming") }
        val repo = FileSystemRepository().apply { tempDir = tmp.newFolder("cache") }
        val broker = ReplacingBroker()
        val plan = listOf(CopyItem(source, source.name, replaceExisting = false))
        assertFalse(repo.tryElevatedCopyOrMove(plan, destination, move = false, elevated = broker))
        assertFalse(repo.tryElevatedCopyOrMove(plan, destination, move = true, elevated = broker))
        assertTrue(broker.copyTargets.isEmpty())
        assertEquals(0, broker.mkdirCalls)
        assertEquals(0, broker.renameCalls)
        assertEquals(0, broker.deleteCalls)
    }

    @Test fun createOnlyCopyFromProtectedSourcePublishesLocallyWithoutPrivilegedWriteToUserTarget() = runBlocking {
        val directory = tmp.newFolder("source")
        val real = File(directory, "new.txt").apply { writeText("protected bytes") }
        val source = object : File(real.path) {
            override fun canRead(): Boolean = false
        }
        val cache = tmp.newFolder("private-cache")
        val dest = tmp.newFolder("public-destination")
        val repo = FileSystemRepository().apply { tempDir = cache }
        val broker = ReplacingBroker()
        assertTrue(repo.tryElevatedCopyOrMove(listOf(CopyItem(source, real.name, false)),
            dest, move = false, elevated = broker))
        assertEquals("protected bytes", File(dest, real.name).readText())
        val onlyBrokerTarget = broker.copyTargets.single()
        assertTrue(onlyBrokerTarget.toPath().startsWith(cache.toPath()))
        assertTrue(real.exists())
        assertEquals(0, broker.deleteCalls)
        assertTrue(cache.list()!!.isEmpty())
    }

    @Test fun lateCollisionIsNotPassedToReplacingBroker() = runBlocking {
        val dest = tmp.newFolder("destination")
        val source = File(tmp.newFolder("source"), "a.txt").apply { writeText("incoming") }
        val resident = File(dest, "a.txt").apply { writeText("late arrival") }
        val repo = FileSystemRepository().apply { tempDir = tmp.newFolder("cache") }
        val broker = ReplacingBroker()
        val result = runCatching { repo.tryElevatedCopyOrMove(listOf(CopyItem(source, source.name, false)),
            dest, move = false, elevated = broker) }
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("late arrival", resident.readText())
        assertTrue(broker.copyTargets.isEmpty())
    }

    @Test fun explicitlyApprovedReplacementRetainsExistingBrokerBehavior() = runBlocking {
        val source = File(tmp.newFolder("source"), "a.txt").apply { writeText("incoming") }
        val dest = tmp.newFolder("destination")
        val resident = File(dest, "a.txt").apply { writeText("old") }
        val repo = FileSystemRepository()
        val broker = ReplacingBroker()
        assertTrue(repo.tryElevatedCopyOrMove(listOf(CopyItem(source, source.name, true)),
            dest, move = false, elevated = broker))
        assertEquals("incoming", resident.readText())
        assertEquals(listOf(resident), broker.copyTargets)
    }
}
