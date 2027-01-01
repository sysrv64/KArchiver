package com.kerneldroid.karchiver.data.archive

import android.content.Context
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TaskKind { EXTRACT, COMPRESS, COPY, MOVE }

enum class TaskStatus { QUEUED, RUNNING, DONE, FAILED, CANCELLED, PAUSED }

data class ArchiveTask(
    val id: Long,
    val kind: TaskKind,
    val title: String,
    val subtitle: String,
    val status: TaskStatus,
    val done: Long,
    val total: Long,
    val createdAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val speedText: String? = null,
    val etaText: String? = null,
    val message: String? = null,
    /** An app-process job that stops at its own safe boundary, not via ArchiveService. */
    val cooperativePause: Boolean = false,
) {
    val isActive: Boolean get() = status == TaskStatus.QUEUED || status == TaskStatus.RUNNING
    val fraction: Float? get() = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
}

object TaskManager {
    const val MAX_PARALLEL = 2
    const val MAX_FINISHED_TASKS = 50

    @Volatile
    var onCancelTask: ((Long) -> Unit)? = null

    @Volatile
    var onCancelAll: (() -> Unit)? = null

    private val lock = Any()
    private val nextId = AtomicLong(0L)
    private val byId = LinkedHashMap<Long, ArchiveTask>()
    private val pendingStarts = HashMap<Long, OpSpec?>()
    private val completions = ConcurrentHashMap<Long, CompletableDeferred<ArchiveTask>>()
    internal class ProgressSlot {
        val done = AtomicLong(0L)
        val total = AtomicLong(0L)
    }

    private val stagingCounts = ConcurrentHashMap<Long, AtomicInteger>()
    private val liveProgress = ConcurrentHashMap<Long, ProgressSlot>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<Long>()

    private val _tasks = MutableStateFlow<List<ArchiveTask>>(emptyList())
    val tasks: StateFlow<List<ArchiveTask>> = _tasks.asStateFlow()

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        if (appContext == null) {
            synchronized(lock) {
                if (appContext == null) {
                    appContext = context.applicationContext
                }
            }
        }
    }

    fun startExtract(
        context: Context,
        archive: File,
        destDir: File,
        password: String?,
        elevationMode: String,
        onlyNames: List<String>? = null,
        title: String? = null,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null,
        approvedReplacements: Set<String> = emptySet()
    ): Long {
        attach(context)
        val id = create(TaskKind.EXTRACT, title ?: archive.name, destDir.absolutePath)
        ArchiveService.startExtractTask(context, id, archive, destDir, password, elevationMode, onlyNames, relaxLimits, passwordChars, approvedReplacements)
        return id
    }

    fun startCompress(
        context: Context,
        sources: List<File>,
        dest: File,
        format: CompressFormat,
        password: String?,
        elevationMode: String,
        title: String? = null,
        level: Int = -1,
        encryptHeader: Boolean = true,
        splitSizeBytes: Long = 0L,
        passwordChars: CharArray? = null
    ): Long {
        attach(context)
        val id = create(TaskKind.COMPRESS, title ?: dest.name, dest.name)
        ArchiveService.startCompressTask(context, id, sources, dest, format, password, elevationMode, level, encryptHeader, splitSizeBytes, passwordChars)
        return id
    }

    fun startPaste(
        context: Context,
        sources: List<File>,
        destDir: File,
        move: Boolean,
        policy: ConflictPolicy,
        existingNames: Set<String>,
        elevationMode: String,
        title: String? = null
    ): Long {
        attach(context)
        val kind = if (move) TaskKind.MOVE else TaskKind.COPY
        val defaultTitle = title ?: when (sources.size) {
            0 -> destDir.name
            1 -> sources.first().name
            else -> "${sources.first().name} (+${sources.size - 1})"
        }
        val id = create(kind, defaultTitle, destDir.absolutePath)
        ArchiveService.startPasteTask(
            context = context,
            taskId = id,
            sources = sources,
            destDir = destDir,
            move = move,
            policy = policy,
            existingNames = existingNames,
            elevationMode = elevationMode,
            label = defaultTitle
        )
        return id
    }

    fun cancel(id: Long) {
        synchronized(lock) {
            val task = byId[id]
            if (task != null && !task.isActive) return
            if (task != null) cancelledIds.add(id)
            if (task?.cooperativePause == true) return
        }
        PasswordVault.wipe(id)
        val hook = onCancelTask
        if (hook != null) {
            try {
                hook(id)
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.e("TaskManager", "Cancel hook failed for task $id", e)
            }
            return
        }
        markFinished(id, TaskStatus.CANCELLED)
    }

    fun cancelAll() {
        val (activeIds, onlyCooperative) = synchronized(lock) {
            val active = byId.values.filter { it.isActive }
            cancelledIds.addAll(active.map { it.id })
            val nonCooperative = active.filterNot { it.cooperativePause }.map { it.id }
            nonCooperative to (active.isNotEmpty() && nonCooperative.isEmpty())
        }
        if (onlyCooperative) return
        val hook = onCancelAll
        if (hook != null) {
            try {
                hook()
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.e("TaskManager", "Cancel-all hook failed", e)
            }
            return
        }
        for (id in activeIds) {
            PasswordVault.wipe(id)
            markFinished(id, TaskStatus.CANCELLED)
        }
    }

    internal fun markCancelled(id: Long) {
        synchronized(lock) {
            if (byId[id]?.isActive == true) cancelledIds.add(id)
        }
    }

    fun isCancelled(id: Long): Boolean {
        if (cancelledIds.contains(id)) return true
        return synchronized(lock) { byId[id]?.status == TaskStatus.CANCELLED }
    }

    fun remove(id: Long) {
        synchronized(lock) {
            val task = byId[id] ?: return
            if (task.isActive) return
            byId.remove(id)
            publishLocked()
        }
        completions.remove(id)
        cancelledIds.remove(id)
    }

    fun clearFinished() {
        val removed: List<Long>
        synchronized(lock) {
            removed = byId.values.filter { !it.isActive }.map { it.id }
            byId.values.removeAll { !it.isActive }
            publishLocked()
        }
        removed.forEach {
            completions.remove(it)
            cancelledIds.remove(it)
        }
    }

    fun create(kind: TaskKind, title: String, subtitle: String): Long =
        create(kind, title, subtitle, cooperativePause = false)

    internal fun createCooperativeExtract(title: String, subtitle: String): Long =
        create(TaskKind.EXTRACT, title, subtitle, cooperativePause = true)

    private fun create(kind: TaskKind, title: String, subtitle: String, cooperativePause: Boolean): Long {
        val id = nextId.incrementAndGet()
        synchronized(lock) {
            val now = System.currentTimeMillis()
            byId[id] = ArchiveTask(
                id = id,
                kind = kind,
                title = title,
                subtitle = subtitle,
                status = TaskStatus.QUEUED,
                done = 0L,
                total = 0L,
                createdAtMillis = now,
                cooperativePause = cooperativePause
            )
            completions[id] = CompletableDeferred()
            publishLocked()
        }
        return id
    }

    internal fun registerStart(spec: OpSpec): Boolean = synchronized(lock) {
        val task = byId[spec.taskId] ?: return@synchronized false
        if (task.cooperativePause || task.status != TaskStatus.QUEUED || spec.taskId in pendingStarts ||
            spec.taskId in cancelledIds || task.kind.name != spec.kind.name || spec.sources.isEmpty()
        ) return@synchronized false
        pendingStarts[spec.taskId] = spec
        true
    }

    internal fun takeStart(id: Long): OpSpec? = synchronized(lock) {
        val spec = pendingStarts[id] ?: return@synchronized null
        // The job can remain queued behind another writer. Do not allow a
        // second registration for the same ID in that interval.
        pendingStarts[id] = null
        spec
    }

    fun isActive(id: Long): Boolean = synchronized(lock) { byId[id]?.isActive == true }

    fun isCooperative(id: Long): Boolean = synchronized(lock) { byId[id]?.cooperativePause == true }

    fun beginStaging(id: Long) {
        if (id <= 0L) return
        stagingCounts.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
    }

    fun endStaging(id: Long) {
        if (id <= 0L) return
        stagingCounts.computeIfPresent(id) { _, count ->
            if (count.decrementAndGet() <= 0) null else count
        }
    }

    fun isStaging(id: Long): Boolean = (stagingCounts[id]?.get() ?: 0) > 0

    fun clearStaging(id: Long) {
        stagingCounts.remove(id)
    }

    internal fun registerLiveProgress(id: Long): ProgressSlot {
        val slot = ProgressSlot()
        if (id > 0L) liveProgress[id] = slot
        return slot
    }

    internal fun readLiveProgress(id: Long): Pair<Long, Long>? {
        val slot = liveProgress[id] ?: return null
        return Pair(slot.done.get(), slot.total.get())
    }

    internal fun clearLiveProgress(id: Long) {
        liveProgress.remove(id)
    }

    inline fun <T> withStaging(id: Long, block: () -> T): T {
        if (id <= 0L) return block()
        beginStaging(id)
        return try {
            block()
        } finally {
            endStaging(id)
        }
    }

    fun markRunning(id: Long) {
        update(id) { task ->
            if (task.status != TaskStatus.QUEUED) task
            else task.copy(status = TaskStatus.RUNNING)
        }
    }

    fun updateProgress(id: Long, done: Long, total: Long) {
        update(id) { task ->
            if (task.status != TaskStatus.RUNNING) task
            else task.copy(done = done, total = total)
        }
    }

    fun updateProgress(
        id: Long,
        done: Long,
        total: Long,
        speedText: String?,
        etaText: String?
    ) {
        update(id) { task ->
            if (task.status != TaskStatus.RUNNING) task
            else task.copy(done = done, total = total, speedText = speedText, etaText = etaText)
        }
    }

    fun markFinished(id: Long, status: TaskStatus, message: String? = null) {
        if (status == TaskStatus.QUEUED || status == TaskStatus.RUNNING) return
        val finished: ArchiveTask
        val completion: CompletableDeferred<ArchiveTask>?
        synchronized(lock) {
            val task = byId[id]?.takeIf { it.isActive } ?: return
            finished = task.copy(
                status = status,
                message = message,
                finishedAtMillis = System.currentTimeMillis()
            )
            byId[id] = finished
            // Capture the waiter before StateFlow publication. A collector can
            // immediately dismiss this row or clear the entire finished list.
            completion = completions.remove(id)
            pendingStarts.remove(id)
            cancelledIds.remove(id)
            pruneFinishedLocked()
            publishLocked()
        }
        clearStaging(id)
        clearLiveProgress(id)
        completion?.complete(finished)
    }

    suspend fun await(id: Long): ArchiveTask {
        completions[id]?.let { return it.await() }
        return synchronized(lock) { byId[id] } ?: error("Unknown task $id")
    }

    internal fun orderTasks(list: List<ArchiveTask>): List<ArchiveTask> {
        val running = list
            .filter { it.status == TaskStatus.RUNNING }
            .sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
        val queued = list
            .filter { it.status == TaskStatus.QUEUED }
            .sortedWith(compareBy({ it.createdAtMillis }, { it.id }))
        val finished = list
            .filter { !it.isActive }
            .sortedWith(
                compareByDescending<ArchiveTask> { it.finishedAtMillis ?: it.createdAtMillis }
                    .thenByDescending { it.id }
            )
        return running + queued + finished
    }

    private fun pruneFinishedLocked() {
        val finishedTasks = byId.values
            .filter { !it.isActive }
            .sortedWith(
                compareByDescending<ArchiveTask> { it.finishedAtMillis ?: it.createdAtMillis }
                    .thenByDescending { it.id }
            )
        if (finishedTasks.size <= MAX_FINISHED_TASKS) return
        val toEvict = finishedTasks.drop(MAX_FINISHED_TASKS).map { it.id }
        for (evictedId in toEvict) {
            byId.remove(evictedId)
        }
    }

    private inline fun update(id: Long, transform: (ArchiveTask) -> ArchiveTask) {
        synchronized(lock) {
            val task = byId[id] ?: return
            val updated = transform(task)
            if (updated != task) {
                byId[id] = updated
                publishLocked()
            }
        }
    }

    private fun publishLocked() {
        val ordered = orderTasks(byId.values.toList())
        _tasks.value = ordered
        _activeCount.value = _tasks.value.count { it.isActive }
    }
}
