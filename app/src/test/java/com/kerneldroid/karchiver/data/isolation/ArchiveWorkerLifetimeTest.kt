package com.kerneldroid.karchiver.data.isolation

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ArchiveWorkerLifetimeTest {
    @Test
    fun lifetimeStartsAtFirstBindingAndCannotBeExtended() {
        val lifetime = ArchiveWorkerLifetime(100)
        assertFalse(lifetime.admit(0))
        assertTrue(lifetime.bind(1000))
        assertFalse(lifetime.bind(1099))
        assertFalse(lifetime.admit(1100))
        assertFalse(lifetime.claimResponse(1100))
    }

    @Test
    fun oneRequestOneReplyAndNoReuse() {
        val lifetime = ArchiveWorkerLifetime(100)
        assertTrue(lifetime.bind(1000))
        assertTrue(lifetime.admit(1001))
        assertTrue(lifetime.canRun(1099))
        assertFalse(lifetime.admit(1002))
        assertTrue(lifetime.claimResponse(1099))
        assertFalse(lifetime.claimResponse(1099))
        assertFalse(lifetime.canRun(1099))
        assertFalse(lifetime.admit(1099))
    }

    @Test
    fun noLatePublicationOrRestartAfterRetirement() {
        val lifetime = ArchiveWorkerLifetime(100)
        assertTrue(lifetime.bind(1000))
        assertTrue(lifetime.admit(1001))
        assertFalse(lifetime.canRun(1100))
        assertFalse(lifetime.claimResponse(1100))
        lifetime.retire()
        lifetime.retire()
        assertFalse(lifetime.bind(1200))
        assertFalse(lifetime.admit(1201))
        assertFalse(lifetime.claimResponse(1202))
    }

    @Test
    fun backwardsClockDoesNotReopenAWorker() {
        val lifetime = ArchiveWorkerLifetime(100)
        assertTrue(lifetime.bind(1000))
        assertFalse(lifetime.admit(999))
        assertFalse(lifetime.admit(1001))
        assertFalse(lifetime.claimResponse(999))
    }

    @Test
    fun concurrentRequestsAndResponsesEachHaveOneWinner() {
        val lifetime = ArchiveWorkerLifetime(100)
        assertTrue(lifetime.bind(0))
        val pool = Executors.newFixedThreadPool(8)
        try {
            fun race(action: () -> Boolean): Int {
                val gate = CountDownLatch(1)
                val tasks = List(8) { pool.submit<Boolean> { gate.await(5, TimeUnit.SECONDS); action() } }
                gate.countDown()
                return tasks.count { it.get(5, TimeUnit.SECONDS) }
            }

            assertEquals(1, race { lifetime.admit(1) })
            assertEquals(1, race { lifetime.claimResponse(2) })
            assertFalse(lifetime.canRun(3))
        } finally {
            pool.shutdownNow()
        }
    }
}
