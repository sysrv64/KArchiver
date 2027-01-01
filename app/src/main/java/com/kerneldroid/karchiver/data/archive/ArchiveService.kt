package com.kerneldroid.karchiver.data.archive

import com.kerneldroid.karchiver.data.bestEffort
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.ordinaryArchiveMayExtract
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.moltLockNamespaceOverlaps
import com.kerneldroid.karchiver.data.lowspace.moltMutationMayTouch
import com.kerneldroid.karchiver.data.lowspace.moltOrdinaryExtractionDestinationAllowed
import com.kerneldroid.karchiver.data.buildCopyPlan
import com.kerneldroid.karchiver.data.isSplitVolumeOf
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ArchiveService : Service() {

    companion object {
        const val ACTION_START = "com.kerneldroid.karchiver.data.archive.ArchiveService.ACTION_START"
        const val ACTION_ATTACH_COOPERATIVE = "com.kerneldroid.karchiver.data.archive.ArchiveService.ACTION_ATTACH_COOPERATIVE"
        const val ACTION_CANCEL = "com.kerneldroid.karchiver.data.archive.ArchiveService.ACTION_CANCEL"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val CHANNEL_ID = "archive_ops"
        const val DONE_CHANNEL_ID = "archive_done"
        const val NOTIFICATION_ID = 1
        private const val STALL_TIMEOUT_MS = 5L * 60L * 1000L
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L

        suspend fun attachCooperativeTask(context: Context, taskId: Long) {
            val intent = Intent(context, ArchiveService::class.java)
                .setAction(ACTION_ATTACH_COOPERATIVE)
                .putExtra(EXTRA_TASK_ID, taskId)
            when (CooperativeForeground.awaitPromotion(taskId) {
                checkNotNull(context.startForegroundService(intent)) { "Archive service unavailable" }
            }) {
                CooperativeAdmission.READY -> Unit
                CooperativeAdmission.BUSY -> throw CooperativeArchiveBusyException()
                CooperativeAdmission.UNAVAILABLE -> error("Archive service did not enter the foreground")
            }
        }

        fun startExtractTask(
            context: Context,
            taskId: Long,
            archive: File,
            destDir: File,
            password: String?,
            elevationMode: String,
            onlyNames: List<String>? = null,
            relaxLimits: Boolean = false,
            passwordChars: CharArray? = null,
            approvedReplacements: Set<String> = emptySet()
        ) {
            val spec = OpSpec(
                taskId, OpKind.EXTRACT, archive.name, listOf(archive), destDir, elevationMode,
                onlyNames = onlyNames, relaxLimits = relaxLimits, existingNames = approvedReplacements
            )
            startServiceOrFail(context, spec, password, passwordChars)
        }

        fun startCompressTask(
            context: Context,
            taskId: Long,
            sources: List<File>,
            dest: File,
            format: CompressFormat,
            password: String?,
            elevationMode: String,
            level: Int = -1,
            encryptHeader: Boolean = true,
            splitSizeBytes: Long = 0L,
            passwordChars: CharArray? = null
        ) {
            val spec = OpSpec(
                taskId, OpKind.COMPRESS, dest.name, sources, dest, elevationMode, format,
                level = level, encryptHeader = encryptHeader, splitSizeBytes = splitSizeBytes
            )
            startServiceOrFail(context, spec, password, passwordChars)
        }

        fun startPasteTask(
            context: Context,
            taskId: Long,
            sources: List<File>,
            destDir: File,
            move: Boolean,
            policy: ConflictPolicy,
            existingNames: Set<String>,
            elevationMode: String,
            label: String? = null
        ) {
            val spec = OpSpec(
                taskId, if (move) OpKind.MOVE else OpKind.COPY,
                label ?: sources.firstOrNull()?.name ?: destDir.name, sources, destDir, elevationMode,
                policy = policy, existingNames = existingNames
            )
            startServiceOrFail(context, spec, null)
        }

        private fun startServiceOrFail(
            context: Context,
            spec: OpSpec,
            password: String?,
            passwordChars: CharArray? = null
        ) {
            val taskId = spec.taskId
            try {
                if (passwordChars != null) {
                    if (passwordChars.isNotEmpty()) PasswordVault.putChars(taskId, passwordChars)
                } else if (!password.isNullOrEmpty()) {
                    PasswordVault.put(taskId, password)
                }
                check(TaskManager.registerStart(spec)) { "Task could not be queued" }
                checkNotNull(context.startForegroundService(buildServiceStartIntent(context, taskId))) {
                    "Archive service unavailable"
                }
            } catch (t: Throwable) {
                PasswordVault.wipe(taskId)
                TaskManager.markFinished(taskId, TaskStatus.FAILED, t.message)
                throw t
            }
        }
    }

    private class StallTracker(var lastChangeElapsed: Long) {
        var lastDone: Long = 0L
        var lastTotal: Long = 0L
    }

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, t ->
        KLog.e("ArchiveService", "Uncaught coroutine error", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)
    private val lock = Any()
    private val queue = ArrayDeque<Long>()
    private val specs = HashMap<Long, OpSpec>()
    private val jobs = HashMap<Long, Job>()
    private val speedWindows = HashMap<Long, ArrayDeque<Pair<Long, Long>>>()
    private val stallTrackers = HashMap<Long, StallTracker>()
    private val stalledIds = HashSet<Long>()
    private val cancelledIds = HashSet<Long>()
    private val cooperativeIds = HashSet<Long>()
    private var pollJob: Job? = null
    private var foregroundStarted = false
    private var lastStartId: Int = -1
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var sharedGrants: SafGrants
    private lateinit var sharedSettings: SettingsRepository
    @Volatile private var cachedVolumes: List<AppVolume> = emptyList()
    @Volatile private var cachedVolumesAtMs: Long = 0L
    private var cancelReceiverRegistered = false
    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_CANCEL) return
            val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
            if (taskId > 0L) cancelTask(taskId) else cancelAll()
        }
    }

    override fun onCreate() {
        super.onCreate()
        sharedGrants = SafGrants(applicationContext)
        sharedSettings = SettingsRepository(applicationContext)
        bestEffort {
            ContextCompat.registerReceiver(
                this,
                cancelReceiver,
                IntentFilter(ACTION_CANCEL),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            cancelReceiverRegistered = true
        }
        TaskManager.onCancelTask = { id -> scope.launch(Dispatchers.Main.immediate) { cancelTask(id) } }
        TaskManager.onCancelAll = { scope.launch(Dispatchers.Main.immediate) { cancelAll() } }
    }

    private fun freshVolumes(): List<AppVolume> {
        val now = SystemClock.elapsedRealtime()
        if (cachedVolumes.isEmpty() || now - cachedVolumesAtMs > 5_000L) {
            cachedVolumes = runCatching { loadAppVolumes(applicationContext) }.getOrDefault(cachedVolumes)
            cachedVolumesAtMs = now
        }
        return cachedVolumes
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) { lastStartId = startId }
        when (intent?.action) {
            ACTION_CANCEL -> {
                val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                if (taskId > 0L) cancelTask(taskId) else cancelAll()
                return START_NOT_STICKY
            }
            ACTION_ATTACH_COOPERATIVE -> {
                val id = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                val promoted = try {
                    ensureForeground()
                    true
                } catch (_: RuntimeException) {
                    false
                }
                val ready = promoted && id > 0L && TaskManager.isActive(id) && TaskManager.isCooperative(id)
                val regularWorkPending = synchronized(lock) { jobs.isNotEmpty() || queue.isNotEmpty() }
                if (CooperativeForeground.acknowledge(id, ready, regularWorkPending)) {
                    synchronized(lock) { cooperativeIds.add(id) }
                    startPolling()
                    acquireWakeLock()
                    ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
                } else {
                    maybeStopIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val id = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                val spec = acceptForegroundStart(id, getString(R.string.archive_service_unavailable)) {
                    ensureForeground()
                }
                if (spec == null) {
                    maybeStopIfIdle()
                    return START_NOT_STICKY
                }
                synchronized(lock) {
                    specs[spec.taskId] = spec
                    if (!queue.contains(spec.taskId) && !jobs.containsKey(spec.taskId)) {
                        queue.addLast(spec.taskId)
                    }
                }
                startPolling()
                acquireWakeLock()
                pump()
                return START_NOT_STICKY
            }
            else -> {
                maybeStopIfIdle()
                return START_NOT_STICKY
            }
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        ArchiveNotifications.ensureChannels(this)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            ArchiveNotifications.buildAggregateNotification(this),
            if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        foregroundStarted = true
    }

    private fun pump() {
        synchronized(lock) {
            // Molt writes both its input and destination. Path aliases across storage
            // backends cannot be compared safely by the ordinary lexical scope checks.
            while (!CooperativeForeground.hasExclusiveWork &&
                jobs.size < TaskManager.MAX_PARALLEL && queue.isNotEmpty()
            ) {
                val id = queue.first()
                val spec = specs[id]
                if (spec == null) {
                    queue.removeFirst()
                    continue
                }
                // Preserve FIFO for overlapping work. Independent tasks can
                // still use both worker slots without racing on the same tree.
                if (jobs.keys.any { running -> specs[running]?.conflictsWith(spec) == true }) break
                if (!CooperativeForeground.reserveRegular(id)) break
                queue.removeFirst()
                try {
                    launchOpLocked(spec)
                } catch (e: Throwable) {
                    CooperativeForeground.releaseRegular(id)
                    throw e
                }
            }
        }
        ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
        maybeStopIfIdle()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun launchOpLocked(spec: OpSpec) {
        TaskManager.markRunning(spec.taskId)
        // Even cancellation before dispatch must run the task's cleanup block.
        val job = scope.launch(start = CoroutineStart.ATOMIC) { runTask(spec) }
        jobs[spec.taskId] = job
    }

    private suspend fun runTask(spec: OpSpec) {
        val id = spec.taskId
        var finished = false
        synchronized(lock) {
            stallTrackers[id] = StallTracker(SystemClock.elapsedRealtime())
            speedWindows[id] = ArrayDeque()
        }
        try {
            val preCancelled = synchronized(lock) { cancelledIds.contains(id) } ||
                TaskManager.isCancelled(id) ||
                !TaskManager.isActive(id)
            if (preCancelled) {
                finishTask(spec, OpOutcome.Cancelled)
                finished = true
                return
            }
            var outcome: OpOutcome = try {
                executeOp(spec)
            } catch (_: CancellationException) {
                OpOutcome.Cancelled
            } catch (e: Exception) {
                mapOpFailure(this, e)
            }
            val (stalled, wasCancelled) = synchronized(lock) {
                stalledIds.remove(id) to cancelledIds.remove(id)
            }
            if (wasCancelled || TaskManager.isCancelled(id)) {
                outcome = OpOutcome.Cancelled
            } else if (stalled) {
                outcome = OpOutcome.Failed(getString(R.string.archive_stalled))
            }
            finishTask(spec, outcome)
            finished = true
        } finally {
            if (!finished && TaskManager.isActive(id)) {
                bestEffort {
                    TaskManager.markFinished(
                        id,
                        TaskStatus.FAILED,
                        getString(R.string.archive_operation_failed)
                    )
                }
            }
            PasswordVault.wipe(id)
            TaskManager.clearStaging(id)
            TaskManager.clearLiveProgress(id)
            synchronized(lock) {
                jobs.remove(id)
                specs.remove(id)
                speedWindows.remove(id)
                stallTrackers.remove(id)
                stalledIds.remove(id)
                cancelledIds.remove(id)
            }
            CooperativeForeground.releaseRegular(id)
            // Serialize service start/stop and notification lifecycle on the main thread.
            scope.launch(Dispatchers.Main.immediate) { pump() }
        }
    }

    private suspend fun executeOp(spec: OpSpec): OpOutcome {
        // Volumes, grants and preferences are a per-operation snapshot.
        val repo = FileSystemRepository().apply {
            tempDir = cacheDir
            safBridge = SafBridge(applicationContext, sharedGrants)
        }
        bestEffort {
            repo.safVolumes = freshVolumes()
            repo.safPreferredVolumes = runCatching { sharedGrants.forcedSaf.first() }.getOrDefault(emptySet())
        }
        bestEffort {
            val appSettings = sharedSettings.settings.first()
            repo.elevatedScopes = appSettings.elevatedScopes
            repo.safAutoFallback = appSettings.safAutoFallback
        }
        val engine = elevationEngineFor(spec.elevationMode)
        // The existing regular-worker reservation prevents concurrent Molt
        // admission/maintenance. Recheck the journal at actual worker start
        // (a queued operation may predate the saved recovery), and bind the
        // exact transfer destination plan passed to the repository.
        val journalDir = moltPrivateJournalDirectory()
        val recovery = LowSpaceZipEngine(journalDir).pendingConflictStatus()
        var transferNames = spec.existingNames
        val permitsOperation = when (spec.kind) {
            OpKind.EXTRACT -> ordinaryArchiveMayExtract(spec.sources.single(), recovery) &&
                moltOrdinaryExtractionDestinationAllowed(recovery, spec.dest, journalDir)
            OpKind.COMPRESS -> {
                val normalized = File(spec.dest.parentFile, normalizeArchiveName(spec.dest.name, spec.format))
                val outputPaths = if (spec.splitSizeBytes > 0L) {
                    listOf(normalized, File(normalized.parentFile, normalized.name + ".001"))
                } else listOf(normalized)
                moltMutationMayTouch(recovery, outputPaths, journalDir)
            }
            OpKind.COPY, OpKind.MOVE -> {
                val knownTargets = listOf(spec.dest) + if (spec.kind == OpKind.MOVE) spec.sources else emptyList()
                if (recovery == LowSpacePendingStatus.None &&
                    !moltLockNamespaceOverlaps(knownTargets, journalDir)) true else {
                    val names = transferNames ?: repo.listNames(spec.dest, engine)
                    transferNames = names
                    val plan = buildCopyPlan(spec.sources, names, spec.policy, spec.dest)
                    val paths = plan.map { File(spec.dest, it.destName) } +
                        if (spec.kind == OpKind.MOVE) plan.map { it.source } else emptyList()
                    moltMutationMayTouch(recovery, paths, journalDir)
                }
            }
        }
        if (!permitsOperation) return OpOutcome.Failed(getString(R.string.low_space_zip_mutation_blocked))
        val passwordChars = PasswordVault.take(spec.taskId)
        val coroutineCtx = currentCoroutineContext()
        val result = try {
            when (spec.kind) {
                OpKind.COMPRESS -> {
                    repo.compress(
                        sources = spec.sources,
                        dest = spec.dest,
                        format = spec.format,
                        password = null,
                        taskId = spec.taskId,
                        level = spec.level,
                        encryptHeader = spec.encryptHeader,
                        splitSizeBytes = spec.splitSizeBytes,
                        elevated = engine,
                        passwordChars = passwordChars
                    )
                }
                OpKind.EXTRACT -> {
                    repo.extract(
                        spec.sources.single(),
                        spec.dest,
                        null,
                        engine,
                        spec.elevationMode,
                        spec.onlyNames,
                        spec.taskId,
                        spec.relaxLimits,
                        passwordChars = passwordChars,
                        approvedReplacements = spec.existingNames.orEmpty()
                    )
                }
                OpKind.COPY, OpKind.MOVE -> {
                    val progressSlot = TaskManager.registerLiveProgress(spec.taskId)
                    val cancelled = { TaskManager.isCancelled(spec.taskId) || !coroutineCtx.isActive }
                    val progress = { done: Long, total: Long ->
                        progressSlot.total.set(total)
                        progressSlot.done.set(done)
                    }
                    try {
                        if (spec.kind == OpKind.MOVE) {
                            repo.cut(
                                spec.sources, spec.dest, spec.policy, transferNames, engine,
                                cancelled, progress, spec.taskId
                            )
                        } else {
                            repo.copy(
                                spec.sources, spec.dest, spec.policy, transferNames, engine,
                                cancelled, progress, spec.taskId
                            )
                        }
                    } finally {
                        val finalDone = progressSlot.done.get()
                        val finalTotal = progressSlot.total.get()
                        TaskManager.clearLiveProgress(spec.taskId)
                        if (finalTotal > 0L || finalDone > 0L) {
                            TaskManager.updateProgress(spec.taskId, finalDone, finalTotal)
                        }
                    }
                }
            }
        } finally {
            PasswordVault.wipeChars(passwordChars)
            PasswordVault.wipe(spec.taskId)
        }
        if (result.isSuccess) {
            // A failed scanner notification must not report committed data as lost.
            try { scanOutputs(spec) } catch (_: RuntimeException) { }
            return OpOutcome.Success
        }
        val error = result.exceptionOrNull()
        return if (error is CancellationException) OpOutcome.Cancelled else mapOpFailure(this, checkNotNull(error))
    }

    private fun scanOutputs(spec: OpSpec) {
        when (spec.kind) {
            OpKind.EXTRACT, OpKind.COPY, OpKind.MOVE -> {
                MediaScanHelper.scanTree(applicationContext, spec.dest)
            }
            OpKind.COMPRESS -> {
                val rawDest = spec.dest
                val normalized = File(rawDest.parentFile, normalizeArchiveName(rawDest.name, spec.format))
                val splitParts = if (spec.splitSizeBytes > 0L) {
                    normalized.parentFile?.listFiles()
                        ?.filter { f -> f.isFile && isSplitVolumeOf(f.name, normalized.name) }
                        ?.sortedBy { it.name }
                        .orEmpty()
                } else {
                    emptyList()
                }
                when {
                    splitParts.isNotEmpty() -> splitParts.forEach { MediaScanHelper.scanTree(applicationContext, it) }
                    normalized.exists() -> MediaScanHelper.scanTree(applicationContext, normalized)
                    else -> MediaScanHelper.scanTree(applicationContext, rawDest)
                }
            }
        }
    }

    private fun finishTask(spec: OpSpec, outcome: OpOutcome) {
        val wasActive = TaskManager.tasks.value.firstOrNull { it.id == spec.taskId }?.isActive == true
        if (!wasActive) return
        val status = when (outcome) {
            is OpOutcome.Success -> TaskStatus.DONE
            is OpOutcome.Cancelled -> TaskStatus.CANCELLED
            is OpOutcome.Failed -> TaskStatus.FAILED
        }
        val message = (outcome as? OpOutcome.Failed)?.message
        TaskManager.markFinished(spec.taskId, status, message)
        // Notification permission or channel availability may change mid-task.
        try { ArchiveNotifications.postCompletionNotification(this, spec, outcome) }
        catch (_: RuntimeException) { }
    }

    private fun startPolling() {
        synchronized(lock) {
            if (pollJob?.isActive == true) return
            pollJob = scope.launch {
                while (isActive) {
                    delay(250)
                    pollOnce()
                }
            }
        }
    }

    private fun pollOnce() {
        val ids = synchronized(lock) { jobs.keys.toList() }
        val coopDone = synchronized(lock) {
            val done = cooperativeIds.filterNot { TaskManager.isActive(it) }
            cooperativeIds.removeAll(done.toSet())
            done.isNotEmpty()
        }
        val hasCoop = synchronized(lock) { cooperativeIds.isNotEmpty() }
        if (ids.isEmpty() && !hasCoop) {
            val queueReady = !CooperativeForeground.hasExclusiveWork &&
                synchronized(lock) { queue.isNotEmpty() }
            if (coopDone || queueReady) {
                // Resume queued work after release, including when the cooperative
                // task outlived an earlier ArchiveService instance.
                scope.launch(Dispatchers.Main.immediate) { pump() }
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        for (id in ids) {
            val (done, total) = readTaskProgress(id)
            val speed = recordSample(id, done)
            val speedText = if (speed != null && speed > 0.0) ArchiveNotifications.formatSpeed(this, speed) else null
            val etaText = ArchiveNotifications.formatEta(this, total, done, speed)
            TaskManager.updateProgress(id, done, total, speedText, etaText)
            checkStall(id, done, total, now)
        }
        scope.launch(Dispatchers.Main.immediate) {
            if (synchronized(lock) { jobs.isNotEmpty() || cooperativeIds.isNotEmpty() }) {
                acquireWakeLock()
                ArchiveNotifications.updateAggregateNotification(this@ArchiveService, foregroundStarted)
            } else {
                maybeStopIfIdle()
            }
        }
    }

    private fun checkStall(id: Long, done: Long, total: Long, now: Long) {
        val staging = TaskManager.isStaging(id)
        val stalled = synchronized(lock) {
            val tracker = stallTrackers[id] ?: return
            if (staging || done != tracker.lastDone || total != tracker.lastTotal) {
                tracker.lastDone = done
                tracker.lastTotal = total
                tracker.lastChangeElapsed = now
                false
            } else if (now - tracker.lastChangeElapsed >= STALL_TIMEOUT_MS) {
                stalledIds.add(id)
                true
            } else {
                false
            }
        }
        if (stalled) stallTask(id)
    }

    private fun stallTask(id: Long) {
        bestEffort { if (RustBridge.isLoaded()) RustBridge.cancelTask(id) }
        synchronized(lock) { jobs[id]?.cancel() }
    }

    private fun cancelTask(id: Long) {
        TaskManager.markCancelled(id)
        val isCoop = synchronized(lock) { cooperativeIds.contains(id) } || TaskManager.isCooperative(id)
        if (isCoop) {
            // Cooperative low-space jobs stop at their own verified boundary and mark PAUSED.
            ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
            maybeStopIfIdle()
            return
        }
        var removedQueued = false
        synchronized(lock) {
            if (queue.remove(id)) {
                specs.remove(id)
                removedQueued = true
            }
        }
        if (removedQueued) {
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
            maybeStopIfIdle()
            return
        }
        val job = synchronized(lock) { jobs[id]?.also { cancelledIds.add(id) } }
        if (job != null) {
            bestEffort { if (RustBridge.isLoaded()) RustBridge.cancelTask(id) }
            job.cancel()
        } else {
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
        }
        ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
        maybeStopIfIdle()
    }

    private fun cancelAll() {
        val queued: List<Long>
        val running: List<Long>
        val coop: List<Long>
        synchronized(lock) {
            queued = queue.toList()
            queue.clear()
            running = jobs.keys.toList()
            cancelledIds.addAll(running)
            coop = (cooperativeIds + listOfNotNull(CooperativeForeground.activeTaskId)).toList()
        }
        for (id in coop) {
            TaskManager.markCancelled(id)
        }
        for (id in queued) {
            TaskManager.markCancelled(id)
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            synchronized(lock) { specs.remove(id) }
        }
        for (id in running) {
            TaskManager.markCancelled(id)
            bestEffort { if (RustBridge.isLoaded()) RustBridge.cancelTask(id) }
        }
        val runningJobs = synchronized(lock) { jobs.values.toList() }
        for (job in runningJobs) job.cancel()
        ArchiveNotifications.updateAggregateNotification(this, foregroundStarted)
        maybeStopIfIdle()
    }

    private fun maybeStopIfIdle() {
        synchronized(lock) {
            if (queue.isNotEmpty() || jobs.isNotEmpty() || cooperativeIds.isNotEmpty()) return
            pollJob?.cancel()
            pollJob = null
            releaseWakeLock()
            if (foregroundStarted) {
                bestEffort { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                foregroundStarted = false
            }
            if (lastStartId > 0) stopSelfResult(lastStartId) else stopSelf()
        }
    }

    private fun recordSample(id: Long, doneBytes: Long): Double? {
        val now = SystemClock.elapsedRealtime()
        val window = synchronized(lock) {
            val existing = speedWindows[id] ?: ArrayDeque<Pair<Long, Long>>().also { speedWindows[id] = it }
            existing.addLast(Pair(now, doneBytes))
            while (existing.size > 5) existing.removeFirst()
            existing.toList()
        }
        if (window.size < 2) return null
        val elapsedMs = window.last().first - window.first().first
        val deltaBytes = window.last().second - window.first().second
        if (elapsedMs <= 0L || deltaBytes <= 0L) return null
        return deltaBytes.toDouble() / (elapsedMs / 1000.0)
    }

    private fun readTaskProgress(taskId: Long): Pair<Long, Long> {
        TaskManager.readLiveProgress(taskId)?.let { return it }
        val kind = synchronized(lock) { specs[taskId]?.kind }
        if (kind == OpKind.COPY || kind == OpKind.MOVE) {
            val task = TaskManager.tasks.value.firstOrNull { it.id == taskId }
            return if (task != null) Pair(task.done, task.total) else Pair(0L, 0L)
        }
        return try {
            if (!RustBridge.isLoaded()) {
                Pair(0L, 0L)
            } else {
                val result = RustBridge.getTaskProgress(taskId)
                if (result.size < 2) Pair(0L, 0L) else Pair(result[0], result[1])
            }
        } catch (_: Throwable) {
            Pair(0L, 0L)
        }
    }

    private fun acquireWakeLock() {
        synchronized(lock) {
            try {
                val existing = wakeLock
                if (existing != null) {
                    if (!existing.isHeld) existing.acquire(WAKELOCK_TIMEOUT_MS)
                    return
                }
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "karchiver:archive-op")
                wl.setReferenceCounted(false)
                wl.acquire(WAKELOCK_TIMEOUT_MS)
                wakeLock = wl
            } catch (_: Throwable) {
                wakeLock = null
            }
        }
    }

    private fun releaseWakeLock() {
        val wl = synchronized(lock) {
            val current = wakeLock
            wakeLock = null
            current
        } ?: return
        bestEffort { if (wl.isHeld) wl.release() }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            super.onTimeout(startId, fgsType)
            return
        }
        cancelAll()
        synchronized(lock) {
            pollJob?.cancel()
            pollJob = null
            if (foregroundStarted) {
                bestEffort { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                foregroundStarted = false
            }
        }
        releaseWakeLock()
        stopSelf()
    }

    override fun onDestroy() {
        TaskManager.onCancelTask = null
        TaskManager.onCancelAll = null
        if (cancelReceiverRegistered) {
            cancelReceiverRegistered = false
            bestEffort { unregisterReceiver(cancelReceiver) }
        }
        val pending: Set<Long>
        val coop: Set<Long>
        synchronized(lock) {
            pending = HashSet<Long>(queue).apply { addAll(jobs.keys) }
            coop = HashSet(cooperativeIds)
            queue.clear()
            cooperativeIds.clear()
        }
        for (id in coop) {
            TaskManager.markCancelled(id)
        }
        for (id in pending) {
            TaskManager.markCancelled(id)
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            bestEffort { if (RustBridge.isLoaded()) RustBridge.cancelTask(id) }
        }
        val runningJobs = synchronized(lock) {
            val copy = jobs.values.toList()
            jobs.clear()
            specs.clear()
            speedWindows.clear()
            stallTrackers.clear()
            stalledIds.clear()
            pollJob?.cancel()
            pollJob = null
            copy
        }
        for (job in runningJobs) job.cancel()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
