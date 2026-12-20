package com.kerneldroid.karchiver.data.archive

import com.kerneldroid.karchiver.data.ConflictPolicy
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationHandoffTest {
    @After
    fun cleanup() {
        TaskManager.cancelAll()
        TaskManager.clearFinished()
    }

    private fun op(kind: OpKind, source: String, dest: String, id: Long = 1) =
        OpSpec(id, kind, "sample", listOf(File(source)), File(dest), "off")

    @Test
    fun largeSelectionsAndConflictSnapshotSurviveOnceWithoutCallerMutation() {
        val id = TaskManager.create(TaskKind.MOVE, "notes", "/archive")
        val files = MutableList(25_000) { File("/documents/annual/long_report_number_$it.txt") }
        val names = files.mapTo(linkedSetOf()) { it.name }
        val rawCharacters = files.sumOf { it.path.length } + names.sumOf { it.length }
        assertTrue(rawCharacters > 1024 * 1024)
        val spec = OpSpec(
            id, OpKind.MOVE, "notes", files, File("/archive"), "off",
            policy = ConflictPolicy.KEEP_BOTH, existingNames = names
        )
        assertTrue(TaskManager.registerStart(spec))
        assertFalse(TaskManager.registerStart(spec))
        files.clear()
        names.clear()
        val actual = requireNotNull(TaskManager.takeStart(id))
        assertSame(spec, actual)
        assertEquals(25_000, actual.sources.size)
        assertEquals(25_000, actual.existingNames!!.size)
        assertEquals(ConflictPolicy.KEEP_BOTH, actual.policy)
        assertNull(TaskManager.takeStart(id))
        assertFalse(TaskManager.registerStart(spec))
    }

    @Test
    fun pendingSelectionIsDroppedOnCancellationOrServiceFailure() {
        for (status in listOf(TaskStatus.CANCELLED, TaskStatus.FAILED)) {
            val id = TaskManager.create(TaskKind.EXTRACT, "input", "/out")
            val spec = op(OpKind.EXTRACT, "/archive.zip", "/out", id)
            assertTrue(TaskManager.registerStart(spec))
            if (status == TaskStatus.CANCELLED) TaskManager.cancel(id)
            else TaskManager.markFinished(id, status)
            assertNull(TaskManager.takeStart(id))
            assertFalse(TaskManager.registerStart(spec))
        }
    }

    @Test
    fun staleOrMismatchedStartCannotBeRegistered() {
        val id = TaskManager.create(TaskKind.COMPRESS, "input", "/out")
        assertFalse(TaskManager.registerStart(op(OpKind.MOVE, "/a", "/b", id)))
        assertFalse(TaskManager.registerStart(op(OpKind.COMPRESS, "/a", "/b", -5)))
        TaskManager.markRunning(id)
        assertFalse(TaskManager.registerStart(op(OpKind.COMPRESS, "/a", "/b", id)))
    }

    @Test
    fun overlappingReadsAndWritesAreSerializedButSharedReadsCanRunInParallel() {
        val extract = op(OpKind.EXTRACT, "/a/photos.zip", "/out")
        assertTrue(extract.conflictsWith(op(OpKind.COPY, "/new", "/OUT/nested")))
        assertTrue(extract.conflictsWith(op(OpKind.COMPRESS, "/out/photos", "/bundle.zip")))
        assertTrue(extract.conflictsWith(op(OpKind.MOVE, "/a", "/parking")))
        assertTrue(extract.conflictsWith(op(OpKind.COMPRESS, "/inputs", "/a/photos")))
        assertTrue(extract.conflictsWith(op(OpKind.COPY, "/in", "/tmp/../out")))
        assertFalse(extract.conflictsWith(op(OpKind.COPY, "/a/photos.zip", "/outside")))
        assertFalse(extract.conflictsWith(op(OpKind.EXTRACT, "/a/photos.zip", "/out-2")))
    }

    @Test
    fun duplicateSourceTreeAndSplitOutputReservationsAreConservative() {
        val move = OpSpec(3, OpKind.MOVE, "two", listOf(File("/tree/a"), File("/tree/b")), File("/dst"), "off")
        assertTrue(move.conflictsWith(op(OpKind.COPY, "/tree/b/sub", "/media")))
        val split = OpSpec(4, OpKind.COMPRESS, "split", listOf(File("/input")), File("/out/a.zip"), "off",
            splitSizeBytes = 2048)
        assertTrue(split.conflictsWith(op(OpKind.COPY, "/out/a.zip.001", "/dst")))
        assertFalse(split.conflictsWith(op(OpKind.COPY, "/other", "/dst")))
    }

    @Test
    fun exactCancellationSignalsDoNotHideOrdinaryFailures() {
        assertTrue(isArchiveCancellationMessage("Rust extract failed code=2"))
        assertTrue(isArchiveCancellationMessage("Operation cancelled"))
        assertTrue(isArchiveCancellationMessage("canceled"))
        assertFalse(isArchiveCancellationMessage("Missing invoices/cancelled orders.csv"))
        assertFalse(isArchiveCancellationMessage("Rust extract failed code=20"))
        assertFalse(isArchiveCancellationMessage("Unable to write /code=2/notes"))
    }
}
