package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.elevation.ElevatedEntry
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FileSystemRepositoryAuditFixesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeElevatedFS : ElevatedFS {
        var openWriteCalled = false
        var openCreateExclusiveCalled = false
        var setLastModifiedCalled = false
        var mkdirsCalled = false

        override suspend fun listFiles(dir: File): List<File>? = dir.listFiles()?.toList()
        override suspend fun listDetailed(dir: File): List<ElevatedEntry>? =
            dir.listFiles()?.map { ElevatedEntry(it, it.isDirectory, it.length(), it.lastModified(), 0) }
        override suspend fun deleteRecursively(targets: List<File>): Boolean = false
        override suspend fun rename(src: File, dst: File): Boolean = false
        override suspend fun mkdirs(dir: File): Boolean {
            mkdirsCalled = true
            return true
        }
        override suspend fun chmod(path: File, mode: Int): Boolean = false
        override suspend fun setLastModified(path: File, millis: Long): Boolean {
            setLastModifiedCalled = true
            return true
        }
        override suspend fun copyInto(src: File, dst: File): Boolean = false
        override suspend fun openWriteFd(path: String): android.os.ParcelFileDescriptor? {
            openWriteCalled = true
            return null
        }
        override suspend fun openCreateExclusiveFd(path: String): android.os.ParcelFileDescriptor? {
            openCreateExclusiveCalled = true
            return null
        }
    }

    @Test
    fun createFile_existingFile_doesNotTruncateOrInvokeElevated() = runBlocking {
        val dir = tmp.newFolder("dir")
        val existing = File(dir, "important.txt").apply { writeText("keep-me") }
        val fakeElevated = FakeElevatedFS()
        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(androidData = true, systemPaths = true, writeAccess = true)
        }

        val res = repo.createFile(dir, "important.txt", fakeElevated)

        assertTrue("Expected failure on existing file", res.isFailure)
        assertEquals("keep-me", existing.readText())
        assertFalse("Must not openWriteFd on existing file", fakeElevated.openWriteCalled)
        assertFalse("Must not openCreateExclusiveFd on existing file", fakeElevated.openCreateExclusiveCalled)
        assertFalse("Must not touch mtime on existing file", fakeElevated.setLastModifiedCalled)
    }

    @Test
    fun createDirectory_existingDir_failsAndDoesNotInvokeElevated() = runBlocking {
        val dir = tmp.newFolder("dir2")
        val existing = File(dir, "sub").apply { mkdirs() }
        assertTrue(existing.isDirectory)
        val fakeElevated = FakeElevatedFS()
        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(androidData = true, systemPaths = true, writeAccess = true)
        }

        val res = repo.createDirectory(dir, "sub", fakeElevated)

        assertTrue("Expected failure on existing directory", res.isFailure)
        assertFalse("Must not call elevated mkdirs on existing dir", fakeElevated.mkdirsCalled)
    }

    @Test
    fun cut_sameDirectoryReplace_preservesFile() = runBlocking {
        val dir = tmp.newFolder("same_dir")
        val file = File(dir, "doc.txt").apply { writeText("hello world") }
        val repo = FileSystemRepository()

        val res = repo.cut(listOf(file), dir, ConflictPolicy.REPLACE)

        assertTrue("Expected success (no-op)", res.isSuccess)
        assertTrue("File must not be deleted", file.exists())
        assertEquals("hello world", file.readText())
    }

    @Test
    fun copy_dirIntoItself_failsCleanly() = runBlocking {
        val root = tmp.newFolder("parent")
        val a = File(root, "A").apply { mkdirs() }
        val sub = File(a, "sub").apply { mkdirs() }
        File(a, "file.txt").writeText("data")
        val repo = FileSystemRepository()

        val res = repo.copy(listOf(a), sub, ConflictPolicy.REPLACE)

        assertTrue("Copying directory into its descendant must fail", res.isFailure)
        assertFalse("Descendant copy must not be created", File(sub, "A").exists())
    }

    @Test
    fun cut_dirIntoItself_failsCleanly() = runBlocking {
        val root = tmp.newFolder("parent_cut")
        val a = File(root, "A").apply { mkdirs() }
        val sub = File(a, "sub").apply { mkdirs() }
        val f = File(a, "file.txt").apply { writeText("data") }
        val repo = FileSystemRepository()

        val res = repo.cut(listOf(a), sub, ConflictPolicy.REPLACE)

        assertTrue("Moving directory into its descendant must fail", res.isFailure)
        assertTrue("Original file must remain intact", f.exists())
    }

    @Test
    fun copyExact_and_moveExact_preserveCustomDestName() = runBlocking {
        val srcDir = tmp.newFolder("src")
        val dstDir = tmp.newFolder("dst")
        val orig = File(srcDir, "a.txt").apply { writeText("orig") }
        val existing = File(dstDir, "a.txt").apply { writeText("existing") }
        val keepBothDst = File(dstDir, "a (1).txt")
        val repo = FileSystemRepository()

        val copyRes = repo.copyExact(orig, keepBothDst)
        assertTrue(copyRes.isSuccess)
        assertEquals("existing", existing.readText())
        assertEquals("orig", keepBothDst.readText())

        val backPath = File(srcDir, "a_restored.txt")
        val moveRes = repo.moveExact(keepBothDst, backPath)
        assertTrue(moveRes.isSuccess)
        assertFalse(keepBothDst.exists())
        assertEquals("orig", backPath.readText())
        assertEquals("existing", existing.readText())
    }

    @Test
    fun dirSizeCapped_skipsSymlinkLoops() = runBlocking {
        val dir = tmp.newFolder("sym_loop")
        File(dir, "real.txt").writeBytes(ByteArray(123))
        Files.createSymbolicLink(File(dir, "loop").toPath(), dir.toPath())
        val repo = FileSystemRepository()

        val props = repo.loadProperties(dir, elevated = false)
        assertEquals(123L, props.sizeBytes)
    }

    @Test
    fun delete_brokenSymlink_removesSymlink() = runBlocking {
        val dir = tmp.newFolder("broken_sym")
        val missingTarget = File(dir, "does_not_exist.txt")
        val link = File(dir, "dangling_link")
        Files.createSymbolicLink(link.toPath(), missingTarget.toPath())
        assertTrue(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(link.exists())

        val repo = FileSystemRepository()
        val res = repo.delete(listOf(link))

        assertTrue(res.isSuccess)
        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun delete_elevatedOnlyPath_invokesElevatedDeleteRecursively() = runBlocking {
        val dir = tmp.newFolder("elev_del")
        val invisible = File(dir, "hidden_by_selinux.txt") // does not exist to unprivileged File.exists()
        val deletedByElevated = mutableListOf<File>()
        val fakeElevated = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = emptyList()
            override suspend fun stat(path: String): ElevatedEntry? =
                if (path == invisible.absolutePath) ElevatedEntry(invisible, false, 42L, 0L, 0) else null
            override suspend fun deleteRecursively(targets: List<File>): Boolean {
                deletedByElevated.addAll(targets)
                return true
            }
            override suspend fun mkdirs(dir: File): Boolean = false
            override suspend fun chmod(path: File, mode: Int): Boolean = false
        }
        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(androidData = true, systemPaths = true, writeAccess = true)
        }

        val res = repo.delete(listOf(invisible), fakeElevated)

        assertTrue(res.isSuccess)
        assertEquals(listOf(invisible), deletedByElevated)
    }

    @Test
    fun twoPhaseBatchRename_cyclicRename_succeedsWithoutCollision() = runBlocking {
        val dir = tmp.newFolder("cyclic")
        val a = File(dir, "a.txt").apply { writeText("A") }
        val b = File(dir, "b.txt").apply { writeText("B") }
        val c = File(dir, "c.txt").apply { writeText("C") }
        val repo = FileSystemRepository()

        val res = repo.twoPhaseBatchRename(listOf(a to b, b to c, c to a))

        assertTrue(res.isSuccess)
        assertEquals("C", File(dir, "a.txt").readText())
        assertEquals("A", File(dir, "b.txt").readText())
        assertEquals("B", File(dir, "c.txt").readText())
    }

    @Test
    fun copy_withTaskId_marksStagingDuringElevatedTransfer() = runBlocking {
        val srcDir = tmp.newFolder("staging_src")
        val dstDir = File(tmp.root, "staging_dst_unwritable").apply { mkdirs() }
        val src = File(srcDir, "movie.mkv").apply { writeText("content") }
        val taskId = TaskManager.create(TaskKind.COPY, "movie.mkv", dstDir.absolutePath)
        TaskManager.markRunning(taskId)
        var stagingObservedDuringCopy = false

        val fakeElevated = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = emptyList()
            override suspend fun deleteRecursively(targets: List<File>): Boolean = false
            override suspend fun copyInto(src: File, dst: File): Boolean {
                stagingObservedDuringCopy = TaskManager.isStaging(taskId)
                // A successful elevated stage must actually contain the incoming payload.
                dst.writeText("content")
                return true
            }
            override suspend fun mkdirs(dir: File): Boolean = true
            override suspend fun chmod(path: File, mode: Int): Boolean = false
        }
        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(androidData = true, systemPaths = true, writeAccess = true)
            tempDir = tmp.newFolder("staging-cache")
        }

        // Force nativeCopy to fail by pointing at a non-existent source so elevated fallback runs
        val missingSrc = File(srcDir, "root_only_file.bin")
        assertFalse(missingSrc.exists())
        try {
            val res = repo.copy(
                sources = listOf(missingSrc),
                destDir = dstDir,
                elevated = fakeElevated,
                taskId = taskId
            )
            assertTrue(res.isSuccess)
            assertEquals("content", File(dstDir, missingSrc.name).readText())
            assertTrue("TaskManager.isStaging must be true during elevated copy", stagingObservedDuringCopy)
            assertFalse("TaskManager.isStaging must clear after elevated copy", TaskManager.isStaging(taskId))
        } finally {
            TaskManager.markFinished(taskId, TaskStatus.DONE)
            TaskManager.clearFinished()
        }
    }

    @Test
    fun archiveOps_withoutNativeLibrary_failWithNativeEngineUnavailable() = runBlocking {
        if (System.getProperty("karchiver.requireHostNative") == "true") {
            assumeFalse("This contract is tested in the separate no-native JVM run", RustBridge.isLoaded())
        }
        assertFalse("The no-native JVM run must not load JNI", RustBridge.isLoaded())
        val dir = tmp.newFolder("no_native")
        val src = File(dir, "a.txt").apply { writeText("hello") }
        val zip = File(dir, "out.zip")
        val repo = FileSystemRepository()

        val compressRes = repo.compress(listOf(src), zip, CompressFormat.ZIP)
        assertTrue(compressRes.isFailure)
        assertTrue(compressRes.exceptionOrNull() is IllegalStateException)
        assertEquals(NATIVE_ENGINE_UNAVAILABLE, compressRes.exceptionOrNull()?.message)

        zip.writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18))
        val previewRes = repo.previewArchive(zip)
        assertTrue(previewRes.isFailure)
        assertTrue(previewRes.exceptionOrNull() is IllegalStateException)
        assertEquals(NATIVE_ENGINE_UNAVAILABLE, previewRes.exceptionOrNull()?.message)

        val testRes = repo.testArchive(zip)
        assertTrue(testRes.isFailure)
        assertTrue(testRes.exceptionOrNull() is IllegalStateException)
        assertEquals(NATIVE_ENGINE_UNAVAILABLE, testRes.exceptionOrNull()?.message)
    }
}
