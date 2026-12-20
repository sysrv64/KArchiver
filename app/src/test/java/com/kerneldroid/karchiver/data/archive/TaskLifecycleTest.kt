package com.kerneldroid.karchiver.data.archive

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLifecycleTest {
    @After
    fun cleanup() {
        TaskManager.onCancelTask = null
        TaskManager.onCancelAll = null
        TaskManager.cancelAll()
        TaskManager.clearFinished()
    }

    @Test
    fun cancelAfterCompletionDoesNotRelabelTheResultOrCallAServiceHook() {
        val id = TaskManager.create(TaskKind.COPY, "done", "/out")
        TaskManager.markFinished(id, TaskStatus.DONE)
        var hooked = false
        TaskManager.onCancelTask = { hooked = true }
        TaskManager.cancel(id)
        assertFalse(hooked)
        assertFalse(TaskManager.isCancelled(id))
        assertEquals(TaskStatus.DONE, TaskManager.tasks.value.single { it.id == id }.status)
    }

    @Test
    fun lateCancellationCallbackCannotRelabelAnAlreadyFailedTask() {
        val id = TaskManager.create(TaskKind.MOVE, "docs", "/out")
        TaskManager.markFinished(id, TaskStatus.FAILED, "No room")
        TaskManager.markFinished(id, TaskStatus.CANCELLED)
        assertFalse(TaskManager.isCancelled(id))
        assertEquals(TaskStatus.FAILED, TaskManager.tasks.value.single { it.id == id }.status)
    }

    @Test
    fun awaitingCallerReceivesResultEvenIfListObserverImmediatelyDismissesIt() = runBlocking {
        val id = TaskManager.create(TaskKind.MOVE, "docs", "/out")
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { TaskManager.await(id) }
        val dismiss = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            TaskManager.tasks.first { tasks -> tasks.any { it.id == id && !it.isActive } }
            TaskManager.remove(id)
        }
        TaskManager.markFinished(id, TaskStatus.DONE)
        dismiss.join()
        assertTrue(TaskManager.tasks.value.none { it.id == id })
        try {
            assertEquals(TaskStatus.DONE, withTimeout(1_000) { waiting.await() }.status)
        } finally {
            waiting.cancel()
        }
    }

    @Test
    fun cancelAllNotifiesAlreadyWaitingCallersEvenWhenObserverClearsFinishedList() = runBlocking {
        val ids = List(4) { TaskManager.create(TaskKind.COPY, "item$it", "/out") }
        val waiting = ids.map { id -> async(start = CoroutineStart.UNDISPATCHED) { TaskManager.await(id) } }
        val dismiss = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            TaskManager.tasks.first { tasks -> tasks.any { it.id in ids && !it.isActive } }
            TaskManager.clearFinished()
        }
        TaskManager.cancelAll()
        dismiss.join()
        try {
            val results = withTimeout(1_000) { waiting.map { it.await().status } }
            assertEquals(List(4) { TaskStatus.CANCELLED }, results)
        } finally {
            waiting.forEach { it.cancel() }
        }
    }
}
