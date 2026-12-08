package com.kerneldroid.karchiver.data.archive

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskManagerTest {

    @After
    fun tearDown() {
        TaskManager.onCancelTask = null
        TaskManager.onCancelAll = null
        TaskManager.cancelAll()
        TaskManager.clearFinished()
    }

    @Test
    fun cancelWipesPasswordVaultEvenWithoutServiceHook() {
        val id = TaskManager.create(TaskKind.EXTRACT, "secret.zip", "/tmp")
        PasswordVault.put(id, "top-secret")
        assertTrue(TaskManager.isActive(id))

        TaskManager.cancel(id)

        assertFalse(TaskManager.isActive(id))
        assertTrue(TaskManager.isCancelled(id))
        assertNull("Password must be wiped on early cancel", PasswordVault.take(id))
    }

    @Test
    fun stagingTrackingSupportsNestedScopesAndClearsOnFinish() {
        val id = TaskManager.create(TaskKind.COMPRESS, "out.zip", "out.zip")
        assertFalse(TaskManager.isStaging(id))

        TaskManager.withStaging(id) {
            assertTrue(TaskManager.isStaging(id))
            TaskManager.withStaging(id) {
                assertTrue(TaskManager.isStaging(id))
            }
            assertTrue(TaskManager.isStaging(id))
        }
        assertFalse(TaskManager.isStaging(id))

        TaskManager.beginStaging(id)
        assertTrue(TaskManager.isStaging(id))
        TaskManager.markFinished(id, TaskStatus.DONE)
        assertFalse("Staging state must clear when task finishes", TaskManager.isStaging(id))
    }

    @Test
    fun updateProgressUpdatesRunningTaskAndPreservesSpeedAndEta() {
        val id = TaskManager.create(TaskKind.COPY, "photos", "/dest")
        // Queued task should ignore progress updates
        TaskManager.updateProgress(id, 50L, 100L)
        assertEquals(0L, TaskManager.tasks.value.first { it.id == id }.done)

        TaskManager.markRunning(id)
        TaskManager.updateProgress(id, 256L, 1024L, "10 MB/s", "< 1 min")
        var task = TaskManager.tasks.value.first { it.id == id }
        assertEquals(256L, task.done)
        assertEquals(1024L, task.total)
        assertEquals("10 MB/s", task.speedText)
        assertEquals("< 1 min", task.etaText)

        // 3-arg updateProgress updates done/total without wiping speedText/etaText
        TaskManager.updateProgress(id, 512L, 1024L)
        task = TaskManager.tasks.value.first { it.id == id }
        assertEquals(512L, task.done)
        assertEquals(1024L, task.total)
        assertEquals("10 MB/s", task.speedText)
        assertEquals("< 1 min", task.etaText)
    }

    @Test
    fun isCancelledBecomesTrueImmediatelyEvenWhenServiceHookDefersFinish() {
        val id = TaskManager.create(TaskKind.MOVE, "video.mp4", "/dest")
        TaskManager.markRunning(id)
        assertFalse(TaskManager.isCancelled(id))

        var hookCalledWith = -1L
        TaskManager.onCancelTask = { hookCalledWith = it }

        TaskManager.cancel(id)

        assertEquals(id, hookCalledWith)
        assertTrue("isCancelled must flip true immediately on cancel()", TaskManager.isCancelled(id))

        val id2 = TaskManager.create(TaskKind.COPY, "doc.pdf", "/dest")
        TaskManager.markRunning(id2)
        assertFalse(TaskManager.isCancelled(id2))

        var cancelAllCalled = false
        TaskManager.onCancelAll = { cancelAllCalled = true }

        TaskManager.cancelAll()

        assertTrue(cancelAllCalled)
        assertTrue("isCancelled must flip true immediately on cancelAll()", TaskManager.isCancelled(id2))
    }

    @Test
    fun liveProgressSlotUpdatesLockFreeWithoutEmittingToTasksStateFlowUntilPolled() {
        val id = TaskManager.create(TaskKind.COPY, "large.iso", "/dest")
        TaskManager.markRunning(id)
        val initialSnapshot = TaskManager.tasks.value

        val slot = TaskManager.registerLiveProgress(id)
        for (chunk in 1L..1000L) {
            slot.total.set(1000L * 65536L)
            slot.done.set(chunk * 65536L)
        }

        // Writing to the AtomicLong slot must not mutate or emit to StateFlow
        assertEquals(initialSnapshot, TaskManager.tasks.value)
        assertEquals(0L, TaskManager.tasks.value.first { it.id == id }.done)
        assertEquals(Pair(1000L * 65536L, 1000L * 65536L), TaskManager.readLiveProgress(id))

        // Poll tick publishes once to TaskManager
        val (done, total) = TaskManager.readLiveProgress(id)!!
        TaskManager.updateProgress(id, done, total, "50 MB/s", "< 1 min")
        val updated = TaskManager.tasks.value.first { it.id == id }
        assertEquals(1000L * 65536L, updated.done)
        assertEquals(1000L * 65536L, updated.total)

        // Finishing clears the live progress slot
        TaskManager.markFinished(id, TaskStatus.DONE)
        assertNull(TaskManager.readLiveProgress(id))
    }
}
