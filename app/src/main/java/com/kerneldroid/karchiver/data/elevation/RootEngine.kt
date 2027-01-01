package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.availableStorageBytes
import android.content.Context
import android.os.SystemClock
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.publishSibling
import com.kerneldroid.karchiver.data.transactionalCopy
import com.kerneldroid.karchiver.data.log.KLog
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface RootStatus {
    data object Unknown : RootStatus
    data object Available : RootStatus
    data object Denied : RootStatus
    data object Unavailable : RootStatus
}

object RootEngine : ElevatedFS {
    private const val TAG = "RootEngine"
    private const val PROBE_COMMAND = "id -u"
    private const val EXPECTED_ROOT_UID = "0"
    private const val PROBE_TTL_MS = 30_000L
    private const val CALL_TIMEOUT_MS = 30_000L
    private const val CALL_MIN_TIMEOUT_MS = 1_000L
    private const val CALL_MAX_TIMEOUT_MS = 600_000L
    private const val HANDSHAKE_TIMEOUT_MS = 15_000L
    private const val KILL_GRACE_MS = 2_000L
    private const val STDERR_JOIN_MS = 500L
    private const val MAX_OUTPUT_CHARS = 2_000_000
    private const val MAX_ERROR_CHARS = 8_192
    private const val MARK_PREFIX = "__KARCHIVER_MARK_"
    private const val HELLO_PREFIX = "__KARCHIVER_HELLO_"
    private const val SHELL_DEAD = "\u0000__KARCHIVER_SHELL_DEAD__"

    private val KNOWN_SU_PATHS = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )

    private val probeLock = Mutex()
    private val shellLock = Mutex()
    private val _status = MutableStateFlow<RootStatus>(RootStatus.Unknown)
    val status: StateFlow<RootStatus> = _status.asStateFlow()

    private var cachedAvailable: Boolean? = null
    private var lastProbeMs: Long = 0L

    @kotlin.jvm.Volatile
    private var resolvedSuBinary: String = "su"
    @kotlin.jvm.Volatile
    private var mountMasterRejected = false
    @kotlin.jvm.Volatile
    private var suBinarySeen = false

    private var shellProcess: Process? = null
    private var shellWriter: BufferedWriter? = null
    private var shellLines: LinkedBlockingQueue<String>? = null

    private sealed interface ExecOutcome {
        data class Done(val exitCode: Int, val stdout: String) : ExecOutcome
        data object Missing : ExecOutcome
        data object Failed : ExecOutcome
    }

    private enum class SpawnResult {
        Ready,
        Missing,
        UnsupportedFlag,
        Failed,
    }

    suspend fun refresh() {
        probe()
    }

    suspend fun probe(): Boolean {
        return runProbe(force = true)
    }

    // A passive settings refresh must never launch su or trigger a permission prompt.
    suspend fun refreshIfRunning() {
        shellLock.withLock {
            if (shellProcess?.isAlive != true) {
                _status.compareAndSet(RootStatus.Available, RootStatus.Unknown)
            }
        }
    }

    suspend fun closeShell() {
        withContext(Dispatchers.IO) {
            shellLock.withLock {
                destroyShellLocked()
                _status.value = RootStatus.Unknown
            }
        }
    }

    private suspend fun runShellBool(script: String, timeoutMs: Long = CALL_TIMEOUT_MS): Boolean {
        if (isFreshNegative()) return false
        return when (val outcome = runInteractive(script, timeoutMs, readOnly = false)) {
            is ExecOutcome.Done -> {
                noteSuccess()
                outcome.exitCode == 0
            }
            is ExecOutcome.Missing -> {
                noteMissing()
                false
            }
            is ExecOutcome.Failed -> {
                invalidate()
                false
            }
        }
    }

    /** A passive check can use this authenticated UID-0 shell, never spawn or reconnect su. */
    private suspend fun <T> inspectActiveShell(
        command: String,
        decode: (String, Process) -> T?,
        timeoutMs: Long = 4_000L
    ): T? =
        withContext(Dispatchers.IO) {
            shellLock.withLock {
                val session = shellProcess?.takeIf { it.isAlive } ?: return@withLock null
                if (status.value != RootStatus.Available) return@withLock null
                val answer = sendLocked(command, timeoutMs = timeoutMs)
                if (answer !is ExecOutcome.Done) {
                    destroyShellLocked()
                    _status.value = RootStatus.Unknown
                    return@withLock null
                }
                if (answer.exitCode != 0 || !session.isAlive) null else decode(answer.stdout, session)
            }
        }

    internal suspend fun spaceBudget(path: String): ElevatedSpaceBudget? {
        if (!spaceDirectoryAllowed(path, android.os.Process.myUid(), 0) ||
            !canUseElevatedForPath(path, write = true)) return null
        val command = rootSpaceCommand(File(path)) ?: return null
        return inspectActiveShell(command, ::parseRootSpaceAnswer)?.takeIf { canUseElevatedForPath(path, write = true) }
    }

    internal suspend fun spaceSource(file: File): RootSpaceFile? {
        val parent = file.parentFile ?: return null
        if (!spaceDirectoryAllowed(parent.path, android.os.Process.myUid(), 0) ||
            !com.kerneldroid.karchiver.data.lowspace.LowSpaceFormatDetector.supportsName(file.name) ||
            !canUseElevatedForPath(file.path, write = false)) return null
        val command = rootSpaceSourceCommand(file) ?: return null
        return inspectActiveShell(command, ::parseRootSpaceFile)?.takeIf { canUseElevatedForPath(file.path, write = false) }
    }

    override suspend fun listFiles(dir: File): List<File>? {
        return try {
            if (isFreshNegative()) return null
            when (val outcome = runInteractive("ls -A1 -p -- ${shellQuote(dir.absolutePath)} 2>/dev/null", readOnly = true)) {
                is ExecOutcome.Done -> {
                    noteSuccess()
                    if (outcome.exitCode != 0 && outcome.stdout.isEmpty()) {
                        null
                    } else {
                        parseLsOutput(dir, outcome.stdout)
                    }
                }
                is ExecOutcome.Missing -> {
                    noteMissing()
                    null
                }
                is ExecOutcome.Failed -> {
                    invalidate()
                    null
                }
            }
        } catch (_: Exception) {
            KLog.e(TAG, "listFiles failed")
            null
        }
    }

    override suspend fun deleteRecursively(targets: List<File>): Boolean {
        if (targets.isEmpty()) return true
        return try {
            if (targets.any { !isDeletablePath(it.absolutePath) }) return false
            for (chunk in targets.chunked(200)) {
                val quoted = chunk.joinToString(" ") { shellQuote(it.absolutePath) }
                if (!runShellBool("rm -rf -- $quoted", timeoutMs = 60_000L)) return false
            }
            true
        } catch (_: Exception) {
            KLog.e(TAG, "deleteRecursively failed")
            false
        }
    }

    override suspend fun mkdirs(dir: File): Boolean {
        return try {
            runShellBool("mkdir -p -- ${shellQuote(dir.absolutePath)}")
        } catch (_: Exception) {
            KLog.e(TAG, "mkdirs failed")
            false
        }
    }

    override suspend fun createEmptyFileExclusive(path: File): Boolean {
        return try {
            val qPath = shellQuote(path.absolutePath)
            val parent = path.parentFile?.let { "mkdir -p -- ${shellQuote(it.absolutePath)} && " } ?: ""
            runShellBool("${parent}(set -C; : > $qPath)")
        } catch (_: Exception) {
            KLog.e(TAG, "createEmptyFileExclusive failed")
            false
        }
    }

    @Volatile private var privateCache: File? = null

    fun attachContext(context: Context) {
        privateCache = context.applicationContext.cacheDir
    }

    /**
     * Export one existing, authorized ordinary file into app-private cache.
     * Unknown size, symbolic paths, unexpected output and existing targets all fail closed.
     */
    suspend fun stageFileForAppRead(src: File, dst: File, maxBytes: Long): Boolean =
        stagePrivateRead(src, dst, maxBytes, activeOnly = false, timeoutMs = 600_000L)

    private suspend fun stagePrivateRead(
        src: File, dst: File, maxBytes: Long, activeOnly: Boolean, timeoutMs: Long
    ): Boolean {
        var temporary: File? = null
        return try {
            val source = src.absolutePath
            if (!isRootStagePath(source) || !canUseElevatedForPath(source, write = false) ||
                maxBytes < 0L || isSameOrDescendantPath(src, dst)
            ) return false

            val uid = android.os.Process.myUid()
            if (uid <= 0) return false
            val parent = dst.absoluteFile.parentFile?.canonicalFile ?: return false
            if (!isPrivateRootStageDirectory(parent.path, com.kerneldroid.karchiver.BuildConfig.APPLICATION_ID, uid) ||
                !parent.isDirectory || !parent.canWrite()
            ) return false

            val budget = minOf(maxBytes, (availableStorageBytes(parent) - 16L * 1024L * 1024L).coerceAtLeast(0L))
            val target = File(parent, dst.name)
            if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return false

            // The application, not UID 0, creates and publishes the temporary.
            // The parent is private to this installation; no recursive root mkdir,
            // root chown or root rename is needed for staging.
            val tmp = Files.createTempFile(parent.toPath(), ".karchiver-stage-", ".tmp").toFile()
            temporary = tmp
            val command = rootStageCopyCommand(source, tmp.absolutePath, budget)
            val copied = if (activeOnly) {
                inspectActiveShell(command, { _, _ -> true }, timeoutMs) == true
            } else runShellBool(command, timeoutMs = timeoutMs)
            if (!copied) return false
            if (!Files.isRegularFile(tmp.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                tmp.length() > budget ||
                !canUseElevatedForPath(source, write = false)
            ) return false

            // No replacement: an existing destination is never overwritten.
            Files.move(tmp.toPath(), target.toPath())
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            KLog.e(TAG, "stageFileForAppRead failed")
            false
        } finally {
            temporary?.delete()
        }
    }

    /** Passive previews may reuse an authenticated shell, never launch or reconnect su. */
    internal suspend fun stageGlimpseFile(src: File, dst: File, limit: Long): Boolean {
        if (status.value != RootStatus.Available || limit !in 1..(128L * 1024 * 1024)) return false
        val uid = android.os.Process.myUid()
        if (!protectedPreviewPath(src.absolutePath, uid) ||
            !canUseElevatedForPath(src.absolutePath, write = false)
        ) return false
        return stagePrivateRead(src, dst, limit, activeOnly = true, timeoutMs = 10_000L)
    }

    override suspend fun copyInto(src: File, dst: File): Boolean =
        copyInto(src, dst, replaceExisting = true)

    internal suspend fun copyInto(src: File, dst: File, replaceExisting: Boolean): Boolean = withContext(Dispatchers.IO) {
        var request: File? = null
        try {
            val source = src.absoluteFile
            val destination = dst.absoluteFile
            if (!isRootStagePath(source.path) || !isRootStagePath(destination.path) ||
                isSameOrDescendantPath(source, destination)) return@withContext false

            val localDestination = canPublishRootCopyLocally(destination)
            val localSource = canReadRootCopyLocally(source)
            if (localDestination && localSource) {
                // Ordinary files stay entirely under the app UID.
                transactionalCopy(source, destination, preserveNestedLinks = true, replaceExisting = replaceExisting)
                return@withContext true
            }
            if (!localSource && !canUseElevatedForPath(source.path, write = false)) return@withContext false
            if (!localDestination && !canUseElevatedForPath(destination.path, write = true)) return@withContext false

            val uid = android.os.Process.myUid()
            val cache = privateCache?.canonicalFile ?: return@withContext false
            val pkg = com.kerneldroid.karchiver.BuildConfig.APPLICATION_ID
            if (!isPrivateRootStageDirectory(cache.path, pkg, uid) ||
                !Files.isDirectory(cache.toPath(), LinkOption.NOFOLLOW_LINKS) || !cache.canWrite()) {
                return@withContext false
            }
            // If the destination is itself in app-private cache, keep the
            // staging on that filesystem and publish by move, not a second copy.
            val parent = destination.parentFile?.canonicalFile
            val privateDestination = localDestination && parent != null &&
                isPrivateRootStageDirectory(parent.path, pkg, uid) &&
                Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)
            val stageRoot = if (privateDestination) checkNotNull(parent) else cache
            // The scratch tree must not become a descendant of the tree
            // being copied (including privileged reads of a storage root).
            if (isSameOrDescendantPath(source, stageRoot)) return@withContext false
            val work = Files.createTempDirectory(stageRoot.toPath(), "root-copy-").toFile()
            request = work
            val payload = File(work, "payload")

            if (localSource) {
                // Never let privileged publication walk a source tree that
                // the app has not first copied and checked itself.
                if (!isOrdinaryRootCopyTree(source)) return@withContext false
                transactionalCopy(source, payload, preserveNestedLinks = true, replaceExisting = false)
            } else {
                val entry = stat(source.path) ?: return@withContext false
                val copied = if (entry.isDirectory) {
                    stageRootCopyTree(source, payload, ::listForMeasurement, ::stageFileForAppRead)
                } else {
                    stageFileForAppRead(source, payload, Long.MAX_VALUE)
                }
                if (!copied) return@withContext false
            }
            if (!isOrdinaryRootCopyTree(payload)) return@withContext false

            if (localDestination) {
                if (privateDestination) {
                    publishSibling(payload, destination, replaceExisting = replaceExisting)
                } else {
                    transactionalCopy(payload, destination, preserveNestedLinks = true, replaceExisting = replaceExisting)
                }
                true
            } else {
                // The shell transport cannot safely publish into an
                // attacker-writable ancestor. The narrower trusted-parent
                // path will refuse instead of guessing or retrying with cp.
                if (!rootCopyDestinationTreeAllowed(payload, destination) {
                        canUseElevatedForPath(it, write = true)
                    }) return@withContext false
                val identity = android.system.Os.lstat(payload.path)
                if (identity.st_uid != uid) return@withContext false
                val command = rootTrustedPublishCommand(
                    payload, destination, ".karchiver-root-copy-${UUID.randomUUID()}",
                    identity.st_dev, identity.st_ino, uid, pkg, replaceExisting
                ) ?: return@withContext false
                runShellBool(command, timeoutMs = 600_000L)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            KLog.e(TAG, "copyInto failed")
            false
        } finally {
            request?.let(::deleteSingle)
        }
    }

    override suspend fun chmod(path: File, mode: Int): Boolean {
        if (mode < 0) return false
        return try {
            val octal = String.format(Locale.US, "%o", mode and 0xFFF)
            runShellBool("chmod $octal -- ${shellQuote(path.absolutePath)}")
        } catch (_: Exception) {
            KLog.e(TAG, "chmod failed")
            false
        }
    }

    override suspend fun rename(src: File, dst: File): Boolean {
        return try {
            val qSrc = shellQuote(src.absolutePath)
            val qDst = shellQuote(dst.absolutePath)
            val parent = dst.parentFile?.let { "mkdir -p -- ${shellQuote(it.absolutePath)} && " } ?: ""
            runShellBool("${parent}[ ! -e $qDst ] && [ ! -L $qDst ] && mv -- $qSrc $qDst", timeoutMs = 60_000L)
        } catch (_: Exception) {
            KLog.e(TAG, "rename failed")
            false
        }
    }

    override suspend fun setLastModified(path: File, millis: Long): Boolean {
        if (millis < 0L) return false
        return try {
            val epochSec = millis / 1000L
            val stamp = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(millis))
            val qPath = shellQuote(path.absolutePath)
            runShellBool("(touch -m -d @$epochSec -- $qPath 2>/dev/null || touch -m -t $stamp -- $qPath 2>/dev/null || touch -t $stamp $qPath)")
        } catch (_: Exception) {
            KLog.e(TAG, "setLastModified failed")
            false
        }
    }

    private fun discoverSuBinary(): String {
        val current = resolvedSuBinary
        if (current != "su" && File(current).canExecute()) return current
        for (candidate in KNOWN_SU_PATHS) {
            if (candidate == "su") continue
            if (File(candidate).canExecute()) {
                resolvedSuBinary = candidate
                return candidate
            }
        }
        return "su"
    }

    private suspend fun isFreshNegative(): Boolean {
        probeLock.withLock {
            val cached = cachedAvailable
            if (cached == null) return false
            if (SystemClock.elapsedRealtime() - lastProbeMs >= PROBE_TTL_MS) return false
            return !cached
        }
    }

    private suspend fun noteSuccess() {
        probeLock.withLock {
            cachedAvailable = true
            lastProbeMs = SystemClock.elapsedRealtime()
            _status.value = RootStatus.Available
        }
    }

    private suspend fun noteMissing() {
        probeLock.withLock {
            cachedAvailable = false
            lastProbeMs = SystemClock.elapsedRealtime()
            _status.value = RootStatus.Unavailable
        }
    }

    private suspend fun invalidate() {
        probeLock.withLock {
            cachedAvailable = null
            lastProbeMs = 0L
            _status.value = RootStatus.Unknown
        }
    }

    private suspend fun runProbe(force: Boolean): Boolean {
        probeLock.withLock {
            if (!force) {
                val cached = cachedAvailable
                if (cached != null && SystemClock.elapsedRealtime() - lastProbeMs < PROBE_TTL_MS) {
                    return cached
                }
            }
            val probed = probeRootUnderLock()
            cachedAvailable = probed == RootStatus.Available
            lastProbeMs = SystemClock.elapsedRealtime()
            _status.value = probed
            return probed == RootStatus.Available
        }
    }

    private suspend fun probeRootUnderLock(): RootStatus {
        return try {
            when (val outcome = runInteractive(PROBE_COMMAND, readOnly = true)) {
                is ExecOutcome.Done ->
                    if (outcome.exitCode == 0 && outcome.stdout.trim() == EXPECTED_ROOT_UID) {
                        RootStatus.Available
                    } else {
                        RootStatus.Denied
                    }
                is ExecOutcome.Missing -> RootStatus.Unavailable
                is ExecOutcome.Failed -> RootStatus.Denied
            }
        } catch (_: Exception) {
            KLog.e(TAG, "root probe failed")
            RootStatus.Denied
        }
    }

    private suspend fun runInteractive(
        script: String,
        timeoutMs: Long = CALL_TIMEOUT_MS,
        readOnly: Boolean
    ): ExecOutcome {
        return withContext(Dispatchers.IO) {
            shellLock.withLock {
                try {
                    for (attempt in fsAttempts(readOnly)) {
                        when (ensureShellLocked()) {
                            SpawnResult.Missing -> return@withLock ExecOutcome.Missing
                            SpawnResult.Failed, SpawnResult.UnsupportedFlag -> return@withLock ExecOutcome.Failed
                            SpawnResult.Ready -> {
                                val result = sendLocked(script, timeoutMs)
                                if (result !is ExecOutcome.Failed) return@withLock result
                                destroyShellLocked()
                            }
                        }
                    }
                    ExecOutcome.Failed
                } catch (_: Exception) {
                    destroyShellLocked()
                    ExecOutcome.Failed
                }
            }
        }
    }

    private fun shellSpawnChain(): List<List<String>> {
        val su = discoverSuBinary()
        val chain = ArrayList<List<String>>()
        if (!mountMasterRejected) {
            chain.add(listOf(su, "--mount-master"))
            chain.add(listOf(su, "-mm"))
        }
        chain.add(listOf(su, "0"))
        chain.add(listOf(su))
        if (su != "su") {
            chain.add(listOf("su"))
        }
        return chain
    }

    private fun ensureShellLocked(): SpawnResult {
        try {
            val proc = shellProcess
            val writer = shellWriter
            val queue = shellLines
            if (proc != null && writer != null && queue != null) {
                val alive = try {
                    proc.isAlive
                } catch (_: Exception) {
                    false
                }
                if (alive) return SpawnResult.Ready
                destroyShellLocked()
            } else {
                destroyShellLocked()
            }
            var anyNotMissing = false
            for (args in shellSpawnChain()) {
                val isMasterForm = args.contains("--mount-master") || args.contains("-mm")
                when (tryStartShell(args)) {
                    SpawnResult.Ready -> {
                        return SpawnResult.Ready
                    }
                    SpawnResult.Missing -> {}
                    SpawnResult.UnsupportedFlag -> {
                        anyNotMissing = true
                        if (isMasterForm) {
                            mountMasterRejected = true
                        }
                    }
                    SpawnResult.Failed -> {
                        anyNotMissing = true
                        if (isMasterForm) {
                            mountMasterRejected = true
                        } else {
                            return SpawnResult.Failed
                        }
                    }
                }
            }
            return if (anyNotMissing) SpawnResult.Failed else SpawnResult.Missing
        } catch (_: Exception) {
            return SpawnResult.Failed
        }
    }

    private fun tryStartShell(args: List<String>): SpawnResult {
        destroyShellLocked()
        val process: Process
        try {
            process = ProcessBuilder(args).redirectErrorStream(false).start()
        } catch (_: IOException) {
            return SpawnResult.Missing
        } catch (_: SecurityException) {
            return SpawnResult.Missing
        } catch (_: Exception) {
            return SpawnResult.Failed
        }
        val queue = LinkedBlockingQueue<String>()
        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = try {
                            reader.readLine()
                        } catch (_: Exception) {
                            break
                        }
                        if (line == null) break
                        queue.offer(line)
                    }
                }
            } catch (_: Exception) {
            } finally {
                queue.offer(SHELL_DEAD)
            }
        }, "karchiver-root-stdout")
        readerThread.isDaemon = true
        val stderrDrain = startDrain(process.errorStream, MAX_ERROR_CHARS)
        readerThread.start()
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream))
        shellProcess = process
        shellWriter = writer
        shellLines = queue
        val token = HELLO_PREFIX + UUID.randomUUID().toString().replace("-", "")
        val handshakeStdout = StringBuilder()
        try {
            writer.write("printf '\n%s %s\n' '$token' \"\$(id -u)\"")
            writer.newLine()
            writer.flush()
        } catch (_: Exception) {
            stderrDrain.join(STDERR_JOIN_MS)
            destroyShellLocked()
            return if (isUnsupportedFlag(handshakeStdout.toString(), stderrDrain.content())) {
                SpawnResult.UnsupportedFlag
            } else {
                SpawnResult.Failed
            }
        }
        val deadline = SystemClock.elapsedRealtime() + HANDSHAKE_TIMEOUT_MS
        try {
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) {
                    destroyShellLocked()
                    return SpawnResult.Failed
                }
                val line = queue.poll(remaining, TimeUnit.MILLISECONDS)
                if (line == null) {
                    destroyShellLocked()
                    return SpawnResult.Failed
                }
                if (line == SHELL_DEAD) {
                    stderrDrain.join(STDERR_JOIN_MS)
                    destroyShellLocked()
                    return if (isUnsupportedFlag(handshakeStdout.toString(), stderrDrain.content())) {
                        SpawnResult.UnsupportedFlag
                    } else {
                        SpawnResult.Failed
                    }
                }
                if (line.startsWith("$token ")) {
                    if (!isRootHandshake(line, token)) {
                        destroyShellLocked()
                        return SpawnResult.Failed
                    }
                    suBinarySeen = true
                    return SpawnResult.Ready
                }
                if (handshakeStdout.length < MAX_ERROR_CHARS) {
                    handshakeStdout.append(line).append('\n')
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            destroyShellLocked()
            return SpawnResult.Failed
        } catch (_: Exception) {
            destroyShellLocked()
            return SpawnResult.Failed
        }
    }

    private fun sendLocked(script: String, timeoutMs: Long = CALL_TIMEOUT_MS): ExecOutcome {
        val writer = shellWriter ?: return ExecOutcome.Failed
        val queue = shellLines ?: return ExecOutcome.Failed
        val process = shellProcess
        val mark = MARK_PREFIX + UUID.randomUUID().toString().replace("-", "")
        try {
            if (process != null && !process.isAlive) {
                destroyShellLocked()
                return ExecOutcome.Failed
            }
            writer.write("( $script )")
            writer.newLine()
            if (process != null && !process.isAlive) {
                destroyShellLocked()
                return ExecOutcome.Failed
            }
            writer.write("printf '\n%s %s\n' '$mark' \$?")
            writer.newLine()
            writer.flush()
        } catch (_: Exception) {
            destroyShellLocked()
            return ExecOutcome.Failed
        }
        val output = StringBuilder()
        var overflow = false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(CALL_MIN_TIMEOUT_MS, CALL_MAX_TIMEOUT_MS)
        try {
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) {
                    destroyShellLocked()
                    return ExecOutcome.Failed
                }
                val line = queue.poll(remaining, TimeUnit.MILLISECONDS)
                if (line == null || line == SHELL_DEAD || line.contains(SHELL_DEAD)) {
                    destroyShellLocked()
                    return ExecOutcome.Failed
                }
                if (line.contains(mark)) {
                    // Drain through the marker to preserve framing, but never expose a partial listing.
                    if (overflow) {
                        KLog.w(TAG, "Shell output exceeded the capture limit")
                        return ExecOutcome.Done(1, "")
                    }
                    val code = parseMarkedExitCode(line, mark)
                    return ExecOutcome.Done(code ?: 1, output.toString())
                }
                if (!overflow) {
                    overflow = line.length >= MAX_OUTPUT_CHARS - output.length
                    if (!overflow) output.append(line).append('\n')
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            destroyShellLocked()
            return ExecOutcome.Failed
        } catch (_: Exception) {
            destroyShellLocked()
            return ExecOutcome.Failed
        }
    }

    private fun destroyShellLocked() {
        val writer = shellWriter
        val process = shellProcess
        shellWriter = null
        shellLines = null
        shellProcess = null
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        if (process == null) return
        try {
            process.outputStream.close()
        } catch (_: Exception) {
        }
        try {
            if (!process.isAlive) return
            process.destroy()
            try {
                if (!process.waitFor(KILL_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    internal fun isUnsupportedFlag(stdout: String, stderr: String): Boolean {
        val combined = (stdout + "\n" + stderr).lowercase(Locale.US)
        if (combined.contains("--mount-master")) return true
        if (combined.contains("mount-master")) return true
        if (combined.contains("unrecognized option")) return true
        if (combined.contains("unknown option")) return true
        if (combined.contains("invalid option")) return true
        if (combined.contains("illegal option")) return true
        return false
    }

    private fun startDrain(stream: InputStream, cap: Int): DrainHandle {
        val handle = DrainHandle(stream, cap)
        handle.thread.isDaemon = true
        handle.thread.start()
        return handle
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    override suspend fun stat(path: String): ElevatedEntry? {
        return try {
            if (isFreshNegative()) return null
            val file = File(path)
            val qPath = shellQuote(file.absolutePath)
            // Numeric mode, length and seconds are independent of locale and filename.
            // Follow valid links for browsing, but retain metadata for dangling links.
            val cmd = "stat -L -c '%f %s %Y' -- $qPath 2>/dev/null || stat -c '%f %s %Y' -- $qPath 2>/dev/null"
            when (val outcome = runInteractive(cmd, readOnly = true)) {
                is ExecOutcome.Done -> {
                    noteSuccess()
                    if (outcome.exitCode == 0) parseRootStat(file, outcome.stdout) else null
                }
                is ExecOutcome.Missing -> {
                    noteMissing()
                    null
                }
                is ExecOutcome.Failed -> {
                    invalidate()
                    null
                }
            }
        } catch (_: Exception) {
            KLog.e(TAG, "stat failed")
            null
        }
    }

    override suspend fun listForMeasurement(dir: File): List<ElevatedEntry>? {
        if (isFreshNegative() || !canUseElevatedForPath(dir.absolutePath, write = false)) return null
        val command = rootFolderMeasurementCommand(dir) ?: return null
        return when (val result = runInteractive("export PATH=/system/bin; $command", readOnly = true)) {
            is ExecOutcome.Done -> if (result.exitCode == 0) decodeRootFolderMeasurement(dir, result.stdout) else null
            else -> null
        }
    }

    override suspend fun listDetailed(dir: File): List<ElevatedEntry>? {
        return try {
            if (isFreshNegative()) return null
            when (val outcome = runInteractive("ls -lA -- ${shellQuote(dir.absolutePath)} 2>/dev/null", readOnly = true)) {
                is ExecOutcome.Done -> {
                    noteSuccess()
                    if (outcome.exitCode != 0 && outcome.stdout.isBlank()) {
                        null
                    } else if (outcome.stdout.isBlank()) {
                        emptyList()
                    } else {
                        val symlinks = extractLsSymlinkNames(outcome.stdout)
                        val symlinkDirs = if (symlinks.isNotEmpty()) {
                            resolveSymlinkDirs(dir, symlinks)
                        } else {
                            emptySet()
                        }
                        val parsed = parseLsLong(dir, outcome.stdout, symlinkDirs = symlinkDirs)
                        if (parsed.isNotEmpty()) parsed else listNamesDetailed(dir)
                    }
                }
                is ExecOutcome.Missing -> {
                    noteMissing()
                    null
                }
                is ExecOutcome.Failed -> {
                    invalidate()
                    null
                }
            }
        } catch (_: Exception) {
            KLog.e(TAG, "listDetailed failed")
            null
        }
    }

    private suspend fun resolveSymlinkDirs(dir: File, names: List<String>): Set<String> {
        val result = HashSet<String>()
        val qDir = shellQuote(dir.absolutePath)
        for (chunk in names.chunked(200)) {
            val quotedNames = chunk.joinToString(" ") { shellQuote(it) }
            val cmd = "cd -- $qDir && for n in $quotedNames; do [ -d \"\$n\" ] && printf \'%s\\n\' \"\$n\"; done"
            when (val outcome = runInteractive(cmd, readOnly = true)) {
                is ExecOutcome.Done -> {
                    for (raw in outcome.stdout.split('\n')) {
                        val line = raw.trimEnd('\r')
                        if (line.isNotEmpty()) result.add(line)
                    }
                }
                else -> {}
            }
        }
        return result
    }

    private suspend fun listNamesDetailed(dir: File): List<ElevatedEntry> {
        return try {
            when (val outcome = runInteractive("ls -A1 -p -- ${shellQuote(dir.absolutePath)} 2>/dev/null", readOnly = true)) {
                is ExecOutcome.Done ->
                    if (outcome.exitCode == 0 || outcome.stdout.isNotBlank()) parseLsDetailed(dir, outcome.stdout) else emptyList()
                else -> emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun parseLsDetailed(dir: File, output: String): List<ElevatedEntry> {
        val lines = splitLsLines(output)
        if (lines.isEmpty()) return emptyList()
        val result = ArrayList<ElevatedEntry>(lines.size)
        for (raw in lines) {
            if (raw.isEmpty()) continue
            val line = if (raw.endsWith('\r')) raw.dropLast(1) else raw
            if (line.isEmpty()) continue
            if (line == "." || line == ".." || line == "/") continue
            val isDir = line.endsWith("/") && line.length > 1
            val name = if (isDir) line.dropLast(1) else line
            if (name.isEmpty()) continue
            result.add(ElevatedEntry(File(dir, name), isDir, 0L, 0L, 0))
        }
        return result
    }

    internal fun parseLsOutput(dir: File, output: String): List<File> {
        val names = splitLsLines(output)
        if (names.isEmpty()) return emptyList()
        val result = ArrayList<File>(names.size)
        for (raw in names) {
            if (raw.isEmpty()) continue
            val line = if (raw.endsWith('\r')) raw.dropLast(1) else raw
            if (line.isEmpty()) continue
            if (line == "." || line == ".." || line == "/") continue
            val name = if (line.endsWith("/") && line.length > 1) {
                line.dropLast(1)
            } else if (line == "/") {
                continue
            } else {
                line
            }
            if (name.isEmpty()) continue
            result.add(File(dir, name))
        }
        return result
    }

    private class DrainHandle(
        private val stream: InputStream,
        private val cap: Int,
    ) {
        private val builder = StringBuilder()
        val thread = Thread {
            val buffer = CharArray(4096)
            try {
                stream.bufferedReader().use { reader ->
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        synchronized(builder) {
                            if (builder.length < cap) {
                                builder.append(buffer, 0, read.coerceAtMost(cap - builder.length))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun content(): String {
            synchronized(builder) {
                return builder.toString()
            }
        }

        fun join(timeoutMs: Long) {
            try {
                thread.join(timeoutMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

internal fun parseMarkedExitCode(line: String, mark: String): Int? {
    if (!line.contains(mark)) return null
    return line.substringAfter(mark).trim().toIntOrNull() ?: 1
}

internal fun isOwnAppDataPathForPackage(path: String, pkg: String): Boolean {
    val norm = normalizeElevatedPath(path)
    val pkgEsc = Regex.escape(pkg)
    return Regex("^/data/user/\\d+/$pkgEsc/").containsMatchIn(norm) ||
        Regex("^/data/data/$pkgEsc/").containsMatchIn(norm) ||
        Regex("^/storage/emulated/\\d+/Android/data/$pkgEsc/").containsMatchIn(norm)
}

internal fun isSameOrDescendantPath(parent: File, candidate: File): Boolean {
    val parentCanon = runCatching { parent.canonicalPath }.getOrElse { parent.absolutePath }.trimEnd('/')
    val candidateCanon = runCatching { candidate.canonicalPath }.getOrElse { candidate.absolutePath }.trimEnd('/')
    if (parentCanon.isEmpty()) return true
    return candidateCanon == parentCanon || candidateCanon.startsWith("$parentCanon/")
}

internal fun splitLsLines(output: String): List<String> {
    if (output.isEmpty()) return emptyList()
    val lines = output.split('\n')
    return if (lines.last().isEmpty()) lines.dropLast(1) else lines
}

internal fun isRootHandshake(line: String, token: String): Boolean = line == "$token 0"

internal fun parseRootStat(file: File, output: String): ElevatedEntry? {
    val fields = output.trim().split(' ')
    if (fields.size != 3) return null
    val mode = fields[0].toIntOrNull(16)?.takeIf { it in 0..0xffff } ?: return null
    val size = fields[1].toLongOrNull() ?: return null
    val seconds = fields[2].toLongOrNull() ?: return null
    if (seconds !in Long.MIN_VALUE / 1000L..Long.MAX_VALUE / 1000L) return null
    val directory = mode and 0xf000 == 0x4000
    return ElevatedEntry(file, directory, if (directory) 0L else size, seconds * 1000L, mode and 0xfff)
}
