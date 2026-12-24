package com.kerneldroid.karchiver.presentation.processes

import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.space.BridgePlanner
import org.junit.Assert.*
import org.junit.Test

class ProcessSimulationTest {
    @Test fun mixedIncludesAllStatusesAndIndeterminateProgress() {
        val rows = ProcessSimulation(Scenario.MIXED, 7).tasks
        assertEquals(TaskStatus.entries.toSet(), rows.map { it.status }.toSet())
        assertTrue(rows.any { it.isActive && it.fraction == null })
        assertTrue(rows.all { it.id < 0 })
    }

    @Test fun queueRunsToCompletionWithinParallelLimit() {
        val sim = ProcessSimulation(Scenario.QUEUE, 101)
        assertEquals(100, sim.tasks.size)
        repeat(3300) {
            sim.tick()
            assertTrue(sim.tasks.count { it.status == TaskStatus.RUNNING } <= TaskManager.MAX_PARALLEL)
        }
        assertTrue(sim.tasks.all { it.status == TaskStatus.DONE && it.fraction == 1f })
    }

    @Test fun pauseResumeCancelAndRemoveAreIsolated() {
        val sim = ProcessSimulation(Scenario.MIXED, 7)
        sim.cancel(-1)
        sim.cancel(-2)
        assertEquals(TaskStatus.PAUSED, sim.tasks.single { it.id == -1L }.status)
        assertEquals(TaskStatus.CANCELLED, sim.tasks.single { it.id == -2L }.status)
        sim.resume()
        sim.remove(-1)
        sim.remove(-2)
        assertTrue(sim.tasks.any { it.id == -1L && it.isActive })
        assertFalse(sim.tasks.any { it.id == -2L })
        sim.clearFinished()
        assertTrue(sim.tasks.all { it.isActive })
    }

    @Test fun failuresAndEmptyState() {
        val sim = ProcessSimulation(Scenario.MIXED, 7)
        sim.failRunning()
        assertEquals(2, sim.tasks.count { it.message?.startsWith("EIO") == true })
        assertTrue(ProcessSimulation(Scenario.EMPTY, 7).tasks.isEmpty())
        assertTrue(ProcessSimulation(Scenario.FAILURE, 7).tasks.all { it.status == TaskStatus.FAILED })
    }

    @Test fun realPlannerChargesMetadataAtTheBoundary() {
        val short = budgetProbe(64L * 1048576)
        assertEquals(BridgePlanner.Route.NO_FIT, short.route)
        assertEquals(4096L, short.primaryAll.shortfall)
        assertEquals(BridgePlanner.Route.PRIMARY, budgetProbe(65L * 1048576).route)
    }
}
