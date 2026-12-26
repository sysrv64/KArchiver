package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.archive.CooperativeAdmission
import com.kerneldroid.karchiver.data.archive.CooperativeArchiveBusyException
import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LowSpaceProcessRunnerTest {
    @Test
    fun processesPauseWaitsForTheWorkerAndNeverCallsNativeCancel() = runBlocking {
        val staged = CompletableDeferred<Unit>()
        val letBatchFinish = CompletableDeferred<Unit>()
        var nativeCancel = false
        var cleaned = false
        val previousHook = TaskManager.onCancelTask
        TaskManager.onCancelTask = { nativeCancel = true }
        val entry = LowSpaceProcessRunner.start(
            "Low-space: fixture.zip", "/output",
            LowSpaceProgress(LowSpacePhase.SCANNING), "Extraction failed",
            cleanup = { cleaned = true },
            attachForeground = { id ->
                val admission = CooperativeForeground.awaitPromotion(id) {
                    check(CooperativeForeground.acknowledge(id, promoted = true))
                }
                check(admission == CooperativeAdmission.READY)
            },
        ) { progress, shouldPause ->
            progress(LowSpaceProgress(LowSpacePhase.EXTRACTING, bytesDone = 128, bytesTotal = 256))
            staged.complete(Unit)
            letBatchFinish.await()
            check(shouldPause())
            LowSpaceProcessOutcome(LowSpaceRunResult.Paused(1, 2, 64L))
        }
        try {
            withTimeout(2_000) { staged.await() }
            val row = TaskManager.tasks.value.single { it.id == entry.id }
            assertEquals(TaskStatus.RUNNING, row.status)
            assertEquals(entry.id, CooperativeForeground.activeTaskId)
            assertTrue(row.cooperativePause)
            assertEquals(128L, row.done)
            assertEquals(256L, row.total)

            TaskManager.cancel(entry.id)
            assertFalse(nativeCancel)
            assertTrue(TaskManager.isActive(entry.id))
            assertFalse(entry.outcome.isCompleted)
            letBatchFinish.complete(Unit)
            assertTrue(withTimeout(2_000) { entry.outcome.await() }.result is LowSpaceRunResult.Paused)
            assertEquals(TaskStatus.PAUSED, TaskManager.await(entry.id).status)
            assertNull(CooperativeForeground.activeTaskId)
            assertTrue(cleaned)
        } finally {
            TaskManager.cancel(entry.id)
            letBatchFinish.complete(Unit)
            TaskManager.onCancelTask = previousHook
            if (!TaskManager.isActive(entry.id)) TaskManager.remove(entry.id)
        }
    }

    @Test
    fun rejectedForegroundNeverOpensSourceAndWipesWorkerState() = runBlocking {
        var ran = false
        var wiped = false
        val entry = LowSpaceProcessRunner.start(
            "Molt", "/output", LowSpaceProgress(LowSpacePhase.SCANNING), "Unavailable",
            cleanup = { wiped = true },
            attachForeground = { error("Not allowed to start foreground service") },
        ) { _, _ ->
            ran = true
            error("Must not enter the archive engine")
        }
        try {
            assertTrue(withTimeout(2_000) { entry.outcome.await() }.result is LowSpaceRunResult.Failed)
            assertEquals(TaskStatus.FAILED, TaskManager.await(entry.id).status)
            assertEquals("Unavailable", TaskManager.await(entry.id).message)
            assertFalse(ran)
            assertTrue(wiped)
        } finally {
            TaskManager.remove(entry.id)
        }
    }

    @Test
    fun busyArchiveQueueRefusesMoltBeforeOpeningSource() = runBlocking {
        var opened = false
        var wiped = false
        val entry = LowSpaceProcessRunner.start(
            "Molt", "/output", LowSpaceProgress(LowSpacePhase.SCANNING), "Unavailable",
            cleanup = { wiped = true },
            attachForeground = { id ->
                val admission = CooperativeForeground.awaitPromotion(id) {
                    check(!CooperativeForeground.acknowledge(id, promoted = true, regularWorkPending = true))
                }
                if (admission == CooperativeAdmission.BUSY) throw CooperativeArchiveBusyException()
                error("Expected the active regular queue to block this request")
            },
            formatFailure = { "Failure: ${it.name}" },
        ) { _, _ ->
            opened = true
            error("Must not enter the archive engine")
        }
        try {
            val result = withTimeout(2_000) { entry.outcome.await() }.result as LowSpaceRunResult.Failed
            assertEquals(LowSpaceFailure.ARCHIVE_SERVICE_BUSY, result.failure)
            assertEquals(TaskStatus.FAILED, TaskManager.await(entry.id).status)
            assertEquals("Failure: ARCHIVE_SERVICE_BUSY", TaskManager.await(entry.id).message)
            assertFalse(opened)
            assertTrue(wiped)
            assertNull(CooperativeForeground.activeTaskId)
        } finally {
            TaskManager.remove(entry.id)
        }
    }

    @Test
    fun pauseDuringForegroundPromotionDoesNotEnterSourceSetup() = runBlocking {
        var opened = false
        var cleaned = false
        val entry = LowSpaceProcessRunner.start(
            "Molt", "/output", LowSpaceProgress(LowSpacePhase.SCANNING), "Unavailable",
            cleanup = { cleaned = true },
            attachForeground = { id ->
                val admission = CooperativeForeground.awaitPromotion(id) {
                    check(CooperativeForeground.acknowledge(id, promoted = true))
                }
                check(admission == CooperativeAdmission.READY)
                TaskManager.cancel(id)
            },
        ) { _, _ ->
            opened = true
            error("A queued pause must prevent source setup")
        }
        try {
            val result = withTimeout(2_000) { entry.outcome.await() }.result
            assertTrue(result is LowSpaceRunResult.Paused)
            assertEquals(LowSpacePhase.PAUSED, entry.progress.value.phase)
            assertEquals(TaskStatus.PAUSED, TaskManager.await(entry.id).status)
            assertFalse(opened)
            assertTrue(cleaned)
            assertNull(CooperativeForeground.activeTaskId)
        } finally {
            TaskManager.remove(entry.id)
        }
    }

    @Test
    fun processReportsMappedFailureWithoutRawArchiveDetail() = runBlocking {
        val entry = LowSpaceProcessRunner.start(
            "Molt", "/output", LowSpaceProgress(LowSpacePhase.SCANNING), "Unavailable",
            cleanup = {},
            attachForeground = { id ->
                check(CooperativeForeground.awaitPromotion(id) {
                    check(CooperativeForeground.acknowledge(id, promoted = true))
                } == CooperativeAdmission.READY)
            },
            formatFailure = { "Mapped: ${it.name}" },
        ) { _, _ ->
            LowSpaceProcessOutcome(LowSpaceRunResult.Failed(LowSpaceFailure.SOURCE_CHANGED, "/private/archive.zip"))
        }
        try {
            assertTrue(withTimeout(2_000) { entry.outcome.await() }.result is LowSpaceRunResult.Failed)
            assertEquals("Mapped: SOURCE_CHANGED", TaskManager.await(entry.id).message)
        } finally {
            TaskManager.remove(entry.id)
        }
    }
}
