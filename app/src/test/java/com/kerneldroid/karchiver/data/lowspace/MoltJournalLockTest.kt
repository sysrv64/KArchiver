package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercises the host OS file lock using separate JVM processes, no root or archive changes. */
class MoltJournalLockTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writerBlocksOtherProcessAndAllEngineWriteEntryPointsUntilRelease() {
        val journal = tmp.newFolder("private")
        val dummy = tmp.newFile("untouched.zip").apply { writeText("fixture") }
        val out = tmp.newFolder("out")
        val child = launch(journal, "write")
        try {
            awaitReady(child)
            val engine = LowSpaceZipEngine(journal)
            assertEquals(LowSpacePendingStatus.Busy, engine.pendingJobStatus())
            assertEquals(LowSpacePendingStatus.Busy, engine.pendingConflictStatus())
            assertEquals(LowSpaceFailure.JOB_PENDING, (engine.run(dummy, out) as LowSpaceRunResult.Failed).failure)
            assertEquals(LowSpaceFailure.JOB_PENDING, (engine.resumePendingJob() as LowSpaceRunResult.Failed).failure)
            assertEquals(LowSpaceFailure.JOB_PENDING, (engine.discardPendingJob(dummy) as LowSpaceDiscardResult.Refused).failure)
            assertEquals(LowSpaceFailure.JOB_PENDING, (engine.quarantinePendingJob() as LowSpaceDiscardResult.Refused).failure)
            assertEquals(LowSpaceFailure.JOB_PENDING, (engine.rollbackPendingCut(dummy, out) as LowSpaceRecoveryResult.Refused).failure)
            assertEquals("fixture", dummy.readText())
            assertTrue(out.listFiles()!!.isEmpty())
            assertFalse(LowSpaceZipJournal(journal).hasPending())
        } finally {
            terminate(child)
        }
        val marker = File(journal, MoltJournalLock.NAME)
        val identity = Files.getAttribute(marker.toPath(), "unix:ino")
        assertEquals(LowSpacePendingStatus.None, LowSpaceZipEngine(journal).pendingJobStatus())
        checkNotNull(MoltJournalLock.tryAcquire(journal, write = true)).use { }
        assertEquals(identity, Files.getAttribute(marker.toPath(), "unix:ino"))
        assertEquals(0L, marker.length())
    }

    @Test fun localStatusReadersShareLeaseAndOtherProcessReaderDoesNotExcludeThem() {
        val journal = tmp.newFolder("private")
        val child = launch(journal, "read")
        try {
            awaitReady(child)
            val first = checkNotNull(MoltJournalLock.tryAcquire(journal, write = false))
            val entered = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val other = Thread {
                try {
                    checkNotNull(MoltJournalLock.tryAcquire(journal, write = false)).use {
                        entered.countDown()
                        check(finish.await(10, TimeUnit.SECONDS))
                    }
                } catch (e: Throwable) {
                    failure.set(e)
                    entered.countDown()
                }
            }
            other.start()
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                failure.get()?.let { throw AssertionError(it) }
                assertEquals(LowSpacePendingStatus.None, LowSpaceZipEngine(journal).pendingJobStatus())
                assertNull(MoltJournalLock.tryAcquire(journal, write = true))
                first.close()
                assertNull(MoltJournalLock.tryAcquire(journal, write = true))
            } finally {
                first.close()
                finish.countDown()
                other.join(10_000)
            }
            failure.get()?.let { throw AssertionError(it) }
            assertFalse(other.isAlive)
        } finally {
            terminate(child)
        }
        checkNotNull(MoltJournalLock.tryAcquire(journal, write = true)).use { }
    }

    @Test fun invalidMarkerNeverAuthorizesMutationOrClaimsEmptyStatus() {
        val journal = tmp.newFolder("private")
        val marker = File(journal, MoltJournalLock.NAME)
        val other = tmp.newFile("other").apply { writeText("unchanged") }
        Files.createSymbolicLink(marker.toPath(), other.toPath())
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        assertEquals(LowSpaceFailure.IO_ERROR, (engine.quarantinePendingJob() as LowSpaceDiscardResult.Refused).failure)
        assertEquals("unchanged", other.readText())
        assertTrue(Files.isSymbolicLink(marker.toPath()))
        Files.delete(marker.toPath())

        checkNotNull(MoltJournalLock.tryAcquire(journal, write = true)).use { }
        val alias = File(journal, "second-link")
        Files.createLink(alias.toPath(), marker.toPath())
        assertTrue(engine.pendingConflictStatus() is LowSpacePendingStatus.Unreadable)
        assertFalse(LowSpaceZipJournal(journal).hasPending())
        Files.delete(alias.toPath())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        assertTrue(marker.exists())
        assertFalse(moltMutationMayTouch(LowSpacePendingStatus.None, listOf(marker), journal))
        assertFalse(moltMutationMayTouch(LowSpacePendingStatus.None, listOf(journal), journal))
        assertFalse(moltOrdinaryExtractionDestinationAllowed(LowSpacePendingStatus.None, journal, journal))
        assertTrue(moltMutationMayTouch(LowSpacePendingStatus.None, listOf(File(journal, "notes.txt")), journal))
    }

    private fun launch(directory: File, mode: String): Process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path,
        "-cp", System.getProperty("java.class.path"), MoltJournalLockChild::class.java.name,
        directory.path, mode
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    private fun awaitReady(process: Process) {
        val reply = AtomicReference<String?>()
        val reader = Thread { process.inputStream.bufferedReader().use { reply.set(it.readLine()) } }
        reader.isDaemon = true
        reader.start()
        reader.join(10_000)
        assertEquals("READY", reply.get())
    }

    private fun terminate(process: Process) {
        process.destroyForcibly()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
    }
}

object MoltJournalLockChild {
    @JvmStatic fun main(args: Array<String>) {
        val lease = checkNotNull(MoltJournalLock.tryAcquire(File(args[0]), write = args[1] == "write"))
        lease.use {
            println("READY")
            System.out.flush()
            // Parent kills this process to verify kernel release on death.
            check(System.`in`.read() != -1)
        }
    }
}
