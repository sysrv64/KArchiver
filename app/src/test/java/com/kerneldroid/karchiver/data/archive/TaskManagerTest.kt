package com.kerneldroid.karchiver.data.archive

import org.junit.After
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
}
