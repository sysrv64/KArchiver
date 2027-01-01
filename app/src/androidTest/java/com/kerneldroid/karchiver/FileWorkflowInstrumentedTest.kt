package com.kerneldroid.karchiver

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.ChecksumCalculator
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.search.DeepSearch
import com.kerneldroid.karchiver.data.search.SearchOptions
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import com.kerneldroid.karchiver.data.trash.TrashRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FileWorkflowInstrumentedTest {
    private lateinit var context: Context
    private lateinit var root: File
    private val repo = FileSystemRepository()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val external = requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS))
        root = File(external, "workflow-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
    }

    @After
    fun tearDown() {
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun fileOperationsAndSearch() = runBlocking {
        repo.createDirectory(root, "source").getOrThrow()
        repo.createDirectory(root, "destination").getOrThrow()
        val source = File(root, "source")
        val destination = File(root, "destination")
        repo.createFile(source, "alpha.txt").getOrThrow()
        val first = File(source, "alpha.txt").apply { writeText("abc") }
        val second = File(source, "beta.txt").apply { writeText("unique needle") }
        assertEquals(setOf(first.name, second.name), repo.listDir(source).map { it.name }.toSet())
        val checksum = ChecksumCalculator.compute(first)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", checksum.sha256)
        assertEquals(3L, checksum.bytesRead)
        assertEquals(3L, repo.loadProperties(first).sizeBytes)
        val matches = DeepSearch(repo).run(source, parseSearchQuery("content:needle"), SearchOptions(searchInContent = true), null) {}
        assertEquals(listOf(second.absolutePath), matches.items.map { it.file.absolutePath })
        assertEquals(2, repo.twoPhaseBatchRename(listOf(first to second, second to first)).getOrThrow().size)
        assertEquals("abc", second.readText())
        assertEquals("unique needle", first.readText())
        val renamed = repo.renameFile(first, "renamed.txt").getOrThrow()
        repo.copy(listOf(renamed), destination).getOrThrow()
        val copied = File(destination, renamed.name)
        assertEquals(renamed.readText(), copied.readText())
        renamed.writeText("replacement")
        repo.copy(listOf(renamed), destination, ConflictPolicy.SKIP).getOrThrow()
        assertEquals("unique needle", copied.readText())
        repo.copy(listOf(renamed), destination, ConflictPolicy.REPLACE).getOrThrow()
        assertEquals("replacement", copied.readText())
        repo.copy(listOf(renamed), destination, ConflictPolicy.KEEP_BOTH).getOrThrow()
        assertEquals(2, destination.listFiles()?.size)
        repo.cut(listOf(second), destination).getOrThrow()
        assertFalse(second.exists())
        assertEquals("abc", File(destination, second.name).readText())
        repo.delete(listOf(destination)).getOrThrow()
        assertFalse(destination.exists())
        assertTrue(renamed.exists())
    }

    @Test
    fun trashRestoreAndHistory() = runBlocking {
        val file = File(root, "record.txt").apply { writeText("preserve me") }
        val history = HistoryRepository.get(context)
        val trash = TrashRepository.get(context)
        val entries = mutableListOf<com.kerneldroid.karchiver.data.trash.TrashEntry>()
        try {
            history.record(file)
            history.record(file)
            assertEquals(2, history.entries.first().single { it.path == file.absolutePath }.visitCount)
            val report = trash.trash(listOf(file))
            assertTrue(report.failed.toString(), report.isComplete)
            val entry = report.trashed.single().also { entries.add(it) }
            assertFalse(file.exists())
            assertTrue(trash.existsInTrash(entry))
            val restored = trash.restore(entry).getOrThrow()
            assertEquals(file.absolutePath, restored.absolutePath)
            assertEquals("preserve me", restored.readText())
            assertFalse(trash.existsInTrash(entry))
            val again = trash.trash(listOf(restored))
            assertTrue(again.isComplete)
            val permanent = again.trashed.single().also { entries.add(it) }
            trash.deletePermanently(permanent).getOrThrow()
            assertFalse(trash.existsInTrash(permanent))
            assertFalse(file.exists())
        } finally {
            history.remove(file.absolutePath)
            entries.forEach { if (trash.existsInTrash(it)) trash.deletePermanently(it) }
        }
    }

    @Test
    fun foregroundServiceQueueAndCancellation() = runBlocking {
        val source = File(root, "payload.txt").apply { writeText("service payload") }
        val archive = File(root, "service.zip")
        val dest = File(root, "extracted").apply { mkdirs() }
        val ids = mutableListOf<Long>()
        suspend fun assertDone(id: Long) {
            val task = withTimeout(30_000) { TaskManager.await(id) }
            assertEquals(task.message, TaskStatus.DONE, task.status)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    ids.add(TaskManager.startCompress(activity, listOf(source), archive, CompressFormat.ZIP, null, "off"))
                }
                assertDone(ids.last())
                assertTrue(archive.isFile)
                scenario.onActivity { activity ->
                    ids.add(TaskManager.startExtract(activity, archive, dest, null, "off"))
                }
                assertDone(ids.last())
                assertEquals(source.readText(), File(dest, source.name).readText())
                val queued = mutableListOf<Long>()
                scenario.onActivity { activity ->
                    repeat(6) { index ->
                        val target = File(root, "copy-$index").apply { mkdirs() }
                        queued.add(TaskManager.startPaste(activity, listOf(source), target, false, ConflictPolicy.REPLACE, emptySet(), "off"))
                    }
                    TaskManager.cancel(queued.last())
                }
                ids.addAll(queued)
                queued.dropLast(1).forEach { assertDone(it) }
                assertEquals(TaskStatus.CANCELLED, withTimeout(30_000) { TaskManager.await(queued.last()) }.status)
                repeat(5) { assertEquals(source.readText(), File(root, "copy-$it/${source.name}").readText()) }
                assertFalse(File(root, "copy-5/${source.name}").exists())
                assertTrue(source.exists())
            } finally {
                ids.forEach { TaskManager.cancel(it); TaskManager.remove(it) }
            }
        }
    }
}
