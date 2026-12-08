package com.kerneldroid.karchiver.data.archive

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.content.BroadcastReceiver
import android.content.IntentFilter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.MainActivity
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import kotlinx.coroutines.flow.first
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ArchiveService : Service() {

    companion object {
        const val ACTION_START = "com.kerneldroid.karchiver.data.archive.ArchiveService.ACTION_START"
        const val ACTION_CANCEL = "com.kerneldroid.karchiver.data.archive.ArchiveService.ACTION_CANCEL"
        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_SOURCES = "extra_sources"
        const val EXTRA_ARCHIVE = "extra_archive"
        const val EXTRA_DEST = "extra_dest"
        const val EXTRA_FORMAT = "extra_format"
        const val EXTRA_ELEVATION = "extra_elevation"
        const val EXTRA_ONLY_NAMES = "extra_only_names"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_LEVEL = "extra_level"
        const val EXTRA_ENCRYPT_HEADER = "extra_encrypt_header"
        const val EXTRA_SPLIT_SIZE_BYTES = "extra_split_size_bytes"
        const val EXTRA_RELAX_LIMITS = "extra_relax_limits"
        const val CHANNEL_ID = "archive_ops"
        const val DONE_CHANNEL_ID = "archive_done"
        const val NOTIFICATION_ID = 1
        private const val STALL_TIMEOUT_MS = 5L * 60L * 1000L
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L

        fun startExtractTask(
            context: Context,
            taskId: Long,
            archive: File,
            destDir: File,
            password: String?,
            elevationMode: String,
            onlyNames: List<String>? = null,
            relaxLimits: Boolean = false
        ) {
            val intent = Intent(context, ArchiveService::class.java)
            intent.action = ACTION_START
            intent.putExtra(EXTRA_TASK_ID, taskId)
            intent.putExtra(EXTRA_KIND, OpKind.EXTRACT.name)
            intent.putExtra(EXTRA_LABEL, archive.name)
            intent.putExtra(EXTRA_ARCHIVE, archive.absolutePath)
            intent.putExtra(EXTRA_DEST, destDir.absolutePath)
            intent.putExtra(EXTRA_ELEVATION, elevationMode)
            if (onlyNames != null) {
                intent.putExtra(EXTRA_ONLY_NAMES, onlyNames.toTypedArray())
            }
            if (relaxLimits) {
                intent.putExtra(EXTRA_RELAX_LIMITS, true)
            }
            if (!password.isNullOrEmpty()) {
                PasswordVault.put(taskId, password)
            }
            try {
                context.startForegroundService(intent)
            } catch (t: Throwable) {
                PasswordVault.wipe(taskId)
                TaskManager.markFinished(taskId, TaskStatus.FAILED, t.message)
                throw t
            }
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
            splitSizeBytes: Long = 0L
        ) {
            val intent = Intent(context, ArchiveService::class.java)
            intent.action = ACTION_START
            intent.putExtra(EXTRA_TASK_ID, taskId)
            intent.putExtra(EXTRA_KIND, OpKind.COMPRESS.name)
            intent.putExtra(EXTRA_LABEL, dest.name)
            intent.putExtra(EXTRA_SOURCES, sources.map { it.absolutePath }.toTypedArray())
            intent.putExtra(EXTRA_DEST, dest.absolutePath)
            intent.putExtra(EXTRA_FORMAT, format.name)
            intent.putExtra(EXTRA_ELEVATION, elevationMode)
            intent.putExtra(EXTRA_LEVEL, level)
            intent.putExtra(EXTRA_ENCRYPT_HEADER, encryptHeader)
            if (splitSizeBytes > 0L) {
                intent.putExtra(EXTRA_SPLIT_SIZE_BYTES, splitSizeBytes)
            }
            if (!password.isNullOrEmpty()) {
                PasswordVault.put(taskId, password)
            }
            try {
                context.startForegroundService(intent)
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

    private data class OpSpec(
        val taskId: Long,
        val kind: OpKind,
        val label: String,
        val srcPaths: List<String>?,
        val archivePath: String?,
        val destPath: String,
        val formatName: String?,
        val elevationMode: String,
        val onlyNames: List<String>?,
        val level: Int = -1,
        val encryptHeader: Boolean = true,
        val splitSizeBytes: Long = 0L,
        val relaxLimits: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val queue = ArrayDeque<Long>()
    private val specs = HashMap<Long, OpSpec>()
    private val jobs = HashMap<Long, Job>()
    private val speedWindows = HashMap<Long, ArrayDeque<Pair<Long, Long>>>()
    private val stallTrackers = HashMap<Long, StallTracker>()
    private val stalledIds = HashSet<Long>()
    private val cancelledIds = HashSet<Long>()
    private var pollJob: Job? = null
    private var foregroundStarted = false
    private var lastStartId: Int = -1
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var sharedRepo: FileSystemRepository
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
        sharedRepo = FileSystemRepository().apply {
            tempDir = cacheDir
            safBridge = SafBridge(applicationContext, sharedGrants)
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                cancelReceiver,
                IntentFilter(ACTION_CANCEL),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            cancelReceiverRegistered = true
        }
        TaskManager.onCancelTask = { id -> cancelTask(id) }
        TaskManager.onCancelAll = { cancelAll() }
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
        synchronized(lock) {
            lastStartId = startId
        }
        when (intent?.action) {
            ACTION_CANCEL -> {
                val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                if (taskId > 0L) {
                    cancelTask(taskId)
                } else {
                    cancelAll()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val spec = parseSpec(intent)
                if (spec == null) {
                    val invalidId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                    if (invalidId > 0L) {
                        PasswordVault.wipe(invalidId)
                        TaskManager.markFinished(invalidId, TaskStatus.FAILED, getString(R.string.archive_operation_failed))
                    }
                    ensureForeground()
                    maybeStopIfIdle()
                    return START_NOT_STICKY
                }
                if (!TaskManager.isActive(spec.taskId)) {
                    PasswordVault.wipe(spec.taskId)
                    ensureForeground()
                    maybeStopIfIdle()
                    return START_NOT_STICKY
                }
                synchronized(lock) {
                    specs[spec.taskId] = spec
                    if (!queue.contains(spec.taskId) && !jobs.containsKey(spec.taskId)) {
                        queue.addLast(spec.taskId)
                    }
                }
                ensureForeground()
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

    private fun parseSpec(intent: Intent): OpSpec? {
        val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
        if (taskId <= 0L) return null
        val kindName = intent.getStringExtra(EXTRA_KIND) ?: return null
        val kind = try {
            OpKind.valueOf(kindName)
        } catch (_: Exception) {
            return null
        }
        val label = intent.getStringExtra(EXTRA_LABEL) ?: ""
        val elevationMode = intent.getStringExtra(EXTRA_ELEVATION) ?: "off"
        val dest = intent.getStringExtra(EXTRA_DEST) ?: return null
        return when (kind) {
            OpKind.COMPRESS -> {
                val src = intent.getStringArrayExtra(EXTRA_SOURCES)?.toList()
                val formatName = intent.getStringExtra(EXTRA_FORMAT)
                if (src.isNullOrEmpty() || formatName.isNullOrEmpty()) return null
                OpSpec(
                    taskId = taskId,
                    kind = kind,
                    label = label,
                    srcPaths = src,
                    archivePath = null,
                    destPath = dest,
                    formatName = formatName,
                    elevationMode = elevationMode,
                    onlyNames = null,
                    level = intent.getIntExtra(EXTRA_LEVEL, -1),
                    encryptHeader = intent.getBooleanExtra(EXTRA_ENCRYPT_HEADER, true),
                    splitSizeBytes = intent.getLongExtra(EXTRA_SPLIT_SIZE_BYTES, 0L)
                )
            }
            OpKind.EXTRACT -> {
                val archive = intent.getStringExtra(EXTRA_ARCHIVE) ?: return null
                val onlyNames = intent.getStringArrayExtra(EXTRA_ONLY_NAMES)?.toList()
                OpSpec(
                    taskId = taskId,
                    kind = kind,
                    label = label,
                    srcPaths = null,
                    archivePath = archive,
                    destPath = dest,
                    formatName = null,
                    elevationMode = elevationMode,
                    onlyNames = onlyNames,
                    relaxLimits = intent.getBooleanExtra(EXTRA_RELAX_LIMITS, false)
                )
            }
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        ensureChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildAggregateNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        foregroundStarted = true
    }

    private fun pump() {
        synchronized(lock) {
            while (jobs.size < TaskManager.MAX_PARALLEL && queue.isNotEmpty()) {
                val id = queue.removeFirst()
                val spec = specs[id] ?: continue
                launchOpLocked(spec)
            }
        }
        updateAggregateNotification()
        maybeStopIfIdle()
    }

    private fun launchOpLocked(spec: OpSpec) {
        TaskManager.markRunning(spec.taskId)
        val job = scope.launch { runTask(spec) }
        jobs[spec.taskId] = job
    }

    private suspend fun runTask(spec: OpSpec) {
        val id = spec.taskId
        synchronized(lock) {
            stallTrackers[id] = StallTracker(SystemClock.elapsedRealtime())
            speedWindows[id] = ArrayDeque()
        }
        try {
            val preCancelled = synchronized(lock) { cancelledIds.contains(id) } || !TaskManager.isActive(id)
            if (preCancelled) {
                finishTask(spec, OpOutcome.Cancelled)
                return
            }
            var outcome: OpOutcome = try {
                executeOp(spec)
            } catch (_: CancellationException) {
                OpOutcome.Cancelled
            } catch (e: Exception) {
                mapFailure(e.message)
            }
            val (stalled, wasCancelled) = synchronized(lock) {
                stalledIds.remove(id) to cancelledIds.remove(id)
            }
            if (wasCancelled) {
                outcome = OpOutcome.Cancelled
            } else if (stalled) {
                outcome = OpOutcome.Failed(getString(R.string.archive_stalled))
            }
            finishTask(spec, outcome)
        } finally {
            PasswordVault.wipe(id)
            TaskManager.clearStaging(id)
            synchronized(lock) {
                jobs.remove(id)
                specs.remove(id)
                speedWindows.remove(id)
                stallTrackers.remove(id)
                stalledIds.remove(id)
                cancelledIds.remove(id)
            }
            pump()
        }
    }

    private suspend fun executeOp(spec: OpSpec): OpOutcome {
        val repo = sharedRepo
        runCatching {
            repo.safVolumes = freshVolumes()
            repo.safPreferredVolumes = runCatching { sharedGrants.forcedSaf.first() }.getOrDefault(emptySet())
        }
        runCatching {
            val appSettings = sharedSettings.settings.first()
            repo.elevatedScopes = appSettings.elevatedScopes
            repo.safAutoFallback = appSettings.safAutoFallback
        }
        val engine = elevationEngineFor(spec.elevationMode)
        val passwordChars = PasswordVault.take(spec.taskId)
        val result = try {
            when (spec.kind) {
                OpKind.COMPRESS -> {
                    val sources = spec.srcPaths.orEmpty().map { File(it) }
                    val dest = File(spec.destPath)
                    val format = try {
                        CompressFormat.valueOf(spec.formatName ?: CompressFormat.ZIP.name)
                    } catch (_: Exception) {
                        CompressFormat.ZIP
                    }
                    repo.compress(
                        sources = sources,
                        dest = dest,
                        format = format,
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
                        File(spec.archivePath ?: ""),
                        File(spec.destPath),
                        null,
                        engine,
                        spec.elevationMode,
                        spec.onlyNames,
                        spec.taskId,
                        spec.relaxLimits,
                        passwordChars = passwordChars
                    )
                }
            }
        } finally {
            PasswordVault.wipeChars(passwordChars)
            PasswordVault.wipe(spec.taskId)
        }
        if (result.isSuccess) {
            when (spec.kind) {
                OpKind.EXTRACT -> MediaScanHelper.scanTree(applicationContext, File(spec.destPath))
                OpKind.COMPRESS -> {
                    val rawDest = File(spec.destPath)
                    val format = try {
                        CompressFormat.valueOf(spec.formatName ?: CompressFormat.ZIP.name)
                    } catch (_: Exception) {
                        CompressFormat.ZIP
                    }
                    val normalized = File(rawDest.parentFile, normalizeArchiveName(rawDest.name, format))
                    val prefix = normalized.name + "."
                    val splitParts = if (spec.splitSizeBytes > 0L) {
                        normalized.parentFile?.listFiles()
                            ?.filter { f ->
                                f.isFile && f.name.startsWith(prefix) &&
                                    f.name.removePrefix(prefix).let { tail -> tail.isNotEmpty() && tail.all(Char::isDigit) }
                            }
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
            return OpOutcome.Success
        }
        val error = result.exceptionOrNull()
        return if (error is CancellationException) {
            OpOutcome.Cancelled
        } else {
            mapFailure(error?.message)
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
        postCompletionNotification(spec, outcome)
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
        if (ids.isEmpty()) return
        acquireWakeLock()
        val now = SystemClock.elapsedRealtime()
        for (id in ids) {
            val progress = readTaskProgress(id)
            val done = progress.first
            val total = progress.second
            val speed = recordSample(id, done)
            val speedText = if (speed != null && speed > 0.0) formatSpeed(speed) else null
            val etaText = formatEta(total, done, speed)
            TaskManager.updateProgress(id, done, total, speedText, etaText)
            checkStall(id, done, total, now)
        }
        updateAggregateNotification()
    }

    private fun checkStall(id: Long, done: Long, total: Long, now: Long) {
        val staging = TaskManager.isStaging(id)
        val stalled = synchronized(lock) {
            val tracker = stallTrackers[id] ?: return
            if (staging) {
                tracker.lastDone = done
                tracker.lastTotal = total
                tracker.lastChangeElapsed = now
                false
            } else if (done != tracker.lastDone || total != tracker.lastTotal) {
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
        if (stalled) {
            stallTask(id)
        }
    }

    private fun stallTask(id: Long) {
        try {
            if (RustBridge.isLoaded()) {
                RustBridge.cancelTask(id)
            }
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            jobs[id]?.cancel()
        }
    }

    private fun cancelTask(id: Long) {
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
            updateAggregateNotification()
            maybeStopIfIdle()
            return
        }
        val job = synchronized(lock) {
            jobs[id]?.also { cancelledIds.add(id) }
        }
        if (job != null) {
            try {
                if (RustBridge.isLoaded()) {
                    RustBridge.cancelTask(id)
                }
            } catch (_: Throwable) {
            }
            job.cancel()
        } else {
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
        }
        updateAggregateNotification()
        maybeStopIfIdle()
    }

    private fun cancelAll() {
        val queued: List<Long>
        val running: List<Long>
        synchronized(lock) {
            queued = queue.toList()
            queue.clear()
            running = jobs.keys.toList()
            cancelledIds.addAll(running)
        }
        for (id in queued) {
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            synchronized(lock) { specs.remove(id) }
        }
        for (id in running) {
            try {
                if (RustBridge.isLoaded()) {
                    RustBridge.cancelTask(id)
                }
            } catch (_: Throwable) {
            }
        }
        val runningJobs = synchronized(lock) { jobs.values.toList() }
        for (job in runningJobs) {
            job.cancel()
        }
        updateAggregateNotification()
        maybeStopIfIdle()
    }

    private fun maybeStopIfIdle() {
        synchronized(lock) {
            if (queue.isNotEmpty() || jobs.isNotEmpty()) return
            pollJob?.cancel()
            pollJob = null
            releaseWakeLock()
            if (foregroundStarted) {
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                foregroundStarted = false
            }
            if (lastStartId > 0) {
                stopSelfResult(lastStartId)
            } else {
                stopSelf()
            }
        }
    }

    private fun recordSample(id: Long, doneBytes: Long): Double? {
        val now = SystemClock.elapsedRealtime()
        val window = synchronized(lock) {
            val existing = speedWindows[id] ?: ArrayDeque<Pair<Long, Long>>().also {
                speedWindows[id] = it
            }
            existing.addLast(Pair(now, doneBytes))
            while (existing.size > 5) {
                existing.removeFirst()
            }
            existing.toList()
        }
        if (window.size < 2) {
            return null
        }
        val oldest = window.first()
        val newest = window.last()
        val elapsedMs = newest.first - oldest.first
        if (elapsedMs <= 0L) {
            return null
        }
        val deltaBytes = newest.second - oldest.second
        if (deltaBytes <= 0L) {
            return null
        }
        return deltaBytes.toDouble() / (elapsedMs / 1000.0)
    }

    private fun formatSpeed(speed: Double): String {
        return getString(R.string.archive_speed_format, formatBytes(speed.toLong()))
    }

    private fun formatEta(total: Long, done: Long, speed: Double?): String? {
        if (speed == null || speed <= 0.0) {
            return null
        }
        val remaining = total - done
        if (total <= 0L || remaining <= 0L) {
            return null
        }
        val seconds = remaining / speed
        return when {
            seconds < 60.0 -> getString(R.string.archive_eta_less_minute)
            seconds < 3600.0 -> {
                val mins = ((seconds + 59.0).toLong() / 60L).toInt()
                resources.getQuantityString(R.plurals.archive_eta_minutes, mins, mins)
            }
            else -> {
                val hrs = ((seconds + 3599.0).toLong() / 3600L).toInt()
                resources.getQuantityString(R.plurals.archive_eta_hours, hrs, hrs)
            }
        }
    }

    private fun mapFailure(message: String?): OpOutcome {
        val raw = message ?: ""
        if (raw.contains("ancell", ignoreCase = true)) {
            return OpOutcome.Cancelled
        }
        if (raw.contains("code=2")) {
            return OpOutcome.Cancelled
        }
        return OpOutcome.Failed(sanitizeMessage(raw))
    }

    private fun sanitizeMessage(message: String): String {
        var out = message.trim().replace('\n', ' ').replace('\r', ' ')
        while (out.contains("  ")) {
            out = out.replace("  ", " ")
        }
        if (out.isBlank()) {
            out = getString(R.string.archive_operation_failed)
        }
        if (out.length > 200) {
            out = out.substring(0, 200)
        }
        return out
    }

    private fun readTaskProgress(taskId: Long): Pair<Long, Long> {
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
                    if (!existing.isHeld) {
                        existing.acquire(WAKELOCK_TIMEOUT_MS)
                    }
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
        try {
            if (wl.isHeld) {
                wl.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel =
                    NotificationChannel(CHANNEL_ID, getString(R.string.archive_notif_channel_ops), NotificationManager.IMPORTANCE_LOW)
                manager.createNotificationChannel(channel)
            }
            if (manager.getNotificationChannel(DONE_CHANNEL_ID) == null) {
                val channel =
                    NotificationChannel(DONE_CHANNEL_ID, getString(R.string.archive_notif_channel_done), NotificationManager.IMPORTANCE_DEFAULT)
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildAggregateNotification(): Notification {
        val active = TaskManager.tasks.value.filter { it.isActive }
        val count = active.size
        val title = when (count) {
            0 -> getString(R.string.archive_notif_channel_ops)
            1 -> active.first().title
            else -> resources.getQuantityString(R.plurals.archive_tasks_running_count, count, count)
        }
        val done = active.sumOf { it.done }
        val total = active.sumOf { it.total }
        val indeterminate = total <= 0L
        val text = if (indeterminate) {
            if (done > 0L) {
                getString(R.string.archive_processed_size, formatBytes(done))
            } else {
                getString(R.string.archive_working)
            }
        } else {
            getString(R.string.archive_progress_of, formatBytes(done), formatBytes(total))
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_archive)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            if (total > Int.MAX_VALUE.toLong() || done > Int.MAX_VALUE.toLong()) {
                val percent = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(total.toInt(), done.coerceAtMost(total).toInt(), false)
            }
        }
        val cancelIntent = Intent(ACTION_CANCEL).setPackage(packageName)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val cancelPending = PendingIntent.getBroadcast(this, 2, cancelIntent, pendingFlags)
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.archive_notif_cancel_all), cancelPending)
        return builder.build()
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun updateAggregateNotification() {
        if (!foregroundStarted || !canPostNotifications()) return
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildAggregateNotification())
        } catch (_: Exception) {
        }
    }

    private fun postCompletionNotification(spec: OpSpec, outcome: OpOutcome) {
        if (!canPostNotifications()) return
        ensureChannel()
        val title = TaskManager.tasks.value.firstOrNull { it.id == spec.taskId }?.title
            ?: spec.label
        val text = when (outcome) {
            is OpOutcome.Success -> getString(R.string.archive_completed)
            is OpOutcome.Cancelled -> getString(R.string.archive_status_cancelled)
            is OpOutcome.Failed -> getString(R.string.archive_failed_format, outcome.message)
        }
        val openIntent = Intent(this, MainActivity::class.java)
        openIntent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPending = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)
        val notification = NotificationCompat.Builder(this, DONE_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_archive)
            .setContentIntent(contentPending)
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .build()
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notificationId = 1000 + (spec.taskId % 100000L).toInt()
            manager.notify(notificationId, notification)
        } catch (_: Exception) {
        }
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
                runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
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
            runCatching { unregisterReceiver(cancelReceiver) }
        }
        val pending: Set<Long>
        synchronized(lock) {
            pending = HashSet<Long>(queue).apply { addAll(jobs.keys) }
            queue.clear()
        }
        for (id in pending) {
            PasswordVault.wipe(id)
            TaskManager.markFinished(id, TaskStatus.CANCELLED)
            try {
                if (RustBridge.isLoaded()) {
                    RustBridge.cancelTask(id)
                }
            } catch (_: Throwable) {
            }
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
        for (job in runningJobs) {
            job.cancel()
        }
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
