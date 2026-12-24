package com.kerneldroid.karchiver.presentation.processes

import com.kerneldroid.karchiver.data.archive.ArchiveTask
import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.space.BridgePlanner

internal enum class Scenario { MIXED, QUEUE, FAILURE, EMPTY }

private const val MIB = 1_048_576L

/** Exercise the production planner with one synthetic file and one block of metadata. */
internal fun budgetProbe(available: Long): BridgePlanner.Plan = BridgePlanner.plan(
    listOf(BridgePlanner.Entry(0, 64 * MIB, false)), true, true,
    BridgePlanner.Volume("fixture", available, 4096, 4096, 0, 0, BridgePlanner.Stage.DIRECT),
    null, false
)

/** A deterministic clock, private IDs and no registration with the service. */
internal class ProcessSimulation(scenario: Scenario, count: Int) {
    private var clock = 1000L
    private val initial = listOf(
        TaskStatus.RUNNING, TaskStatus.RUNNING, TaskStatus.QUEUED, TaskStatus.PAUSED,
        TaskStatus.FAILED, TaskStatus.DONE, TaskStatus.CANCELLED
    )
    private val names = listOf("Molt · Photos.zip", "Sources.7z", "DCIM", "Documents")
    var tasks: List<ArchiveTask> = TaskManager.orderTasks(
        List(if (scenario == Scenario.EMPTY) 0 else count.coerceIn(1, 100)) { i ->
            val status = when (scenario) {
                Scenario.MIXED -> initial.getOrElse(i) { TaskStatus.QUEUED }
                Scenario.FAILURE -> TaskStatus.FAILED
                else -> TaskStatus.QUEUED
            }
            val kind = TaskKind.entries[i % TaskKind.entries.size]
            val total = if (i == 1 && status == TaskStatus.RUNNING) 0L else 64 * MIB
            ArchiveTask(
                id = -1L - i, kind = kind, title = "Test ${i + 1} · ${names[i % names.size]}",
                subtitle = "fixture/${kind.name.lowercase()}/${i + 1}",
                status = status, total = total,
                done = when (status) {
                    TaskStatus.DONE -> total
                    TaskStatus.QUEUED -> 0L
                    else -> total / 4
                },
                createdAtMillis = i.toLong(),
                finishedAtMillis = if (status in listOf(TaskStatus.RUNNING, TaskStatus.QUEUED)) null else 100L + i,
                message = if (status == TaskStatus.FAILED) "ENOSPC · simulated" else null,
                cooperativePause = kind == TaskKind.EXTRACT
            )
        }
    )
        private set

    private fun update(transform: (ArchiveTask) -> ArchiveTask) {
        clock++
        tasks = TaskManager.orderTasks(tasks.map(transform))
    }

    fun tick() {
        var slots = TaskManager.MAX_PARALLEL - tasks.count { it.status == TaskStatus.RUNNING }
        update { task ->
            when {
                task.status == TaskStatus.QUEUED && slots > 0 -> {
                    slots--
                    task.copy(status = TaskStatus.RUNNING)
                }
                task.status != TaskStatus.RUNNING -> task
                task.total == 0L -> task.copy(total = 64 * MIB)
                task.done + MIB >= task.total -> task.copy(
                    done = task.total, status = TaskStatus.DONE, finishedAtMillis = clock
                )
                else -> task.copy(done = task.done + MIB)
            }
        }
    }

    fun cancel(id: Long) = update {
        if (it.id != id || !it.isActive) it else it.copy(
            status = if (it.cooperativePause) TaskStatus.PAUSED else TaskStatus.CANCELLED,
            finishedAtMillis = clock
        )
    }

    fun resume() = update {
        if (it.status == TaskStatus.PAUSED) it.copy(status = TaskStatus.QUEUED, finishedAtMillis = null)
        else it
    }

    fun failRunning() = update {
        if (it.status != TaskStatus.RUNNING) it else it.copy(
            status = TaskStatus.FAILED, message = "EIO · simulated", finishedAtMillis = clock
        )
    }

    fun remove(id: Long) { tasks = tasks.filterNot { it.id == id && !it.isActive } }
    fun clearFinished() { tasks = tasks.filter { it.isActive } }
}
