package com.kerneldroid.karchiver.data.archive

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundHandoffTest {
    private fun enqueue(): Long {
        val id = TaskManager.create(TaskKind.COPY, "copy", "test")
        val spec = OpSpec(id, OpKind.COPY, "copy", listOf(File("one")), File("out"), "off")
        assertTrue(TaskManager.registerStart(spec))
        return id
    }

    @Test
    fun failedPromotionCompletesTheOriginalWaiter() = runBlocking {
        val id = enqueue()
        try {
            assertNull(acceptForegroundStart(id, "launch denied") { throw IllegalStateException("background") })
            val done = TaskManager.await(id)
            assertEquals(TaskStatus.FAILED, done.status)
            assertEquals("launch denied", done.message)
            assertNull(TaskManager.takeStart(id))
        } finally {
            TaskManager.remove(id)
        }
    }

    @Test
    fun staleDeliveryCannotFailAnAlreadyRunningOperation() {
        val id = enqueue()
        try {
            assertNotNull(acceptForegroundStart(id, "denied") {})
            TaskManager.markRunning(id)
            assertNull(acceptForegroundStart(id, "denied") { throw SecurityException("not available") })
            assertTrue(TaskManager.isActive(id))
        } finally {
            TaskManager.markFinished(id, TaskStatus.DONE)
            TaskManager.remove(id)
        }
    }

    @Test
    fun cancellationBeforeDeliveryTakesPrecedenceOverASecondFailure() = runBlocking {
        val id = enqueue()
        try {
            TaskManager.markCancelled(id)
            assertNull(acceptForegroundStart(id, "denied") { throw SecurityException("not available") })
            assertEquals(TaskStatus.CANCELLED, TaskManager.await(id).status)
        } finally {
            TaskManager.remove(id)
        }
    }
}
