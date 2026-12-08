package com.kerneldroid.karchiver.data.elevation

import android.os.SystemClock
import com.kerneldroid.karchiver.data.log.KLog
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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

data class ExecResult(val code: Int, val stdout: String)

object RootEngine : ElevatedFS {
    private const val TAG = "RootEngine"
    private const val PROBE_COMMAND = "id -u"
    private const val EXPECTED_ROOT_UID = "0"
    private const val PROBE_TTL_MS = 30_000L
    private const val CALL_TIMEOUT_MS = 30_000L
    private const val CALL_MIN_TIMEOUT_MS = 1_000L
    private const val CALL_MAX_TIMEOUT_MS = 120_000L
    private const val PROBE_ONESHOT_TIMEOUT_MS = 15_000L
    private const val HANDSHAKE_TIMEOUT_MS = 6_000L
    private const val KILL_GRACE_MS = 2_000L
    private const val STREAM_JOIN_MS = 5_000L
    private const val MAX_OUTPUT_CHARS = 2_000_000
    private const val MAX_ERROR_CHARS = 8_192
    private const val MISSING_CODE = 127
    private const val FAILED_CODE = 125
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
    val degradedNamespace: Boolean
        get() = mountMasterRejected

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
        Failed,
    }

    private data class OneShotRaw(
        val code: Int,
        val stdout: String,
        val stderr: String,
        val missing: Boolean,
        val failed: Boolean,
    )

    suspend fun refresh() {
        probe()
    }

    suspend fun probe(): Boolean {
        return runProbe(force = true)
    }

    suspend fun closeShell() {
        withContext(Dispatchers.IO) {
            shellLock.withLock {
                destroyShellLocked()
            }
        }
    }

    suspend fun execOneShot(script: String, timeoutMs: Long = 60000): ExecResult {
        return withContext(Dispatchers.IO) {
            try {
                if (isFreshNegative()) {
                    val absent = _status.value is RootStatus.Unavailable
                    return@withContext ExecResult(if (absent) MISSING_CODE else FAILED_CODE, "")
                }
                val su = discoverSuBinary()
                val useMaster = !mountMasterRejected
                val first = runOneShotInternal(
                    if (useMaster) listOf(su, "--mount-master", "-c", script) else listOf(su, "-c", script),
                    timeoutMs,
                )
                if (first.missing) {
                    if (suBinarySeen) invalidate() else noteMissing()
                    return@withContext ExecResult(MISSING_CODE, first.stdout)
                }
                if (useMaster && first.code != 0 && isUnsupportedFlag(first.stdout, first.stderr)) {
                    mountMasterRejected = true
                    val second = runOneShotInternal(listOf(su, "-c", script), timeoutMs)
                    if (second.missing) {
                        if (suBinarySeen) invalidate() else noteMissing()
                        return@withContext ExecResult(MISSING_CODE, second.stdout)
                    }
                    if (!second.failed) {
                        if (second.code == 0) noteSuccess()
                    } else {
                        invalidate()
                    }
                    return@withContext ExecResult(second.code, second.stdout)
                }
                if (!first.failed) {
                    if (first.code == 0) noteSuccess()
                } else {
                    invalidate()
                }
                ExecResult(first.code, first.stdout)
            } catch (_: Exception) {
                KLog.e(TAG, "execOneShot failed")
                invalidate()
                ExecResult(FAILED_CODE, "")
            }
        }
    }

    private suspend fun runShellBool(script: String, timeoutMs: Long = CALL_TIMEOUT_MS): Boolean {
        if (isFreshNegative()) return false
        return when (val outcome = runInteractive(script, timeoutMs)) {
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

    override suspend fun listFiles(dir: File): List<File>? {
        return try {
            if (isFreshNegative()) return null
            when (val outcome = runInteractive("ls -A1 -p -- ${shellQuote(dir.absolutePath)} 2>/dev/null")) {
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
            val quoted = targets.joinToString(" ") { shellQuote(it.absolutePath) }
            runShellBool("rm -rf -- $quoted", timeoutMs = 60_000L)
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

    private fun isOwnAppDataPath(path: String): Boolean =
        isOwnAppDataPathForPackage(path, com.kerneldroid.karchiver.BuildConfig.APPLICATION_ID)

    override suspend fun copyInto(src: File, dst: File): Boolean {
        return try {
            if (isSameOrDescendantPath(src, dst)) {
                KLog.e(TAG, "copyInto rejected: destination is same as or inside source")
                return false
            }
            val qSrc = shellQuote(src.absolutePath)
            val qDst = shellQuote(dst.absolutePath)
            val parent = dst.parentFile?.let { "mkdir -p -- ${shellQuote(it.absolutePath)} && " } ?: ""
            val copyCmd = "(if [ ! -L $qSrc ] && [ -d $qSrc ]; then mkdir -p -- $qDst && cp -rP -- $qSrc/. $qDst/; else rm -f -- $qDst 2>/dev/null; (cp -Pf -- $qSrc $qDst 2>/dev/null || cp -f -- $qSrc $qDst 2>/dev/null || cat -- $qSrc > $qDst); fi)"
            val ownStaging = isOwnAppDataPath(dst.absolutePath)
            val uid = if (ownStaging) runCatching { android.os.Process.myUid() }.getOrDefault(-1) else -1
            val chownPart = if (ownStaging && uid > 0) " && (chown -R $uid:$uid -- $qDst 2>/dev/null || true)" else ""
            val permsPart = if (ownStaging) " && (if [ -d $qDst ]; then chmod -R u+rwX,go+rX -- $qDst; else chmod 0644 -- $qDst; fi 2>/dev/null || true)" else ""
            val selinuxPart = if (ownStaging) " && (restorecon -R $qDst 2>/dev/null || true)" else ""
            runShellBool("${parent}${copyCmd}${chownPart}${permsPart}${selinuxPart}", timeoutMs = 120_000L)
        } catch (_: Exception) {
            KLog.e(TAG, "copyInto failed")
            false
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
            runShellBool("${parent}mv -- $qSrc $qDst", timeoutMs = 60_000L)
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
            when (val outcome = runInteractive(PROBE_COMMAND)) {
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

    private suspend fun runInteractive(script: String, timeoutMs: Long = CALL_TIMEOUT_MS): ExecOutcome {
        return withContext(Dispatchers.IO) {
            shellLock.withLock {
                try {
                    when (ensureShellLocked()) {
                        SpawnResult.Missing -> ExecOutcome.Missing
                        SpawnResult.Failed -> ExecOutcome.Failed
                        SpawnResult.Ready -> {
                            val first = sendLocked(script, timeoutMs)
                            if (first !is ExecOutcome.Failed) {
                                first
                            } else {
                                destroyShellLocked()
                                when (ensureShellLocked()) {
                                    SpawnResult.Ready -> sendLocked(script, timeoutMs)
                                    SpawnResult.Missing -> ExecOutcome.Missing
                                    SpawnResult.Failed -> ExecOutcome.Failed
                                }
                            }
                        }
                    }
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
            var masterAttemptFailed = false
            var anyNotMissing = false
            for (args in shellSpawnChain()) {
                val isMasterForm = args.contains("--mount-master") || args.contains("-mm")
                when (tryStartShell(args)) {
                    SpawnResult.Ready -> {
                        if (!isMasterForm && masterAttemptFailed) {
                            mountMasterRejected = true
                        }
                        return SpawnResult.Ready
                    }
                    SpawnResult.Missing -> {}
                    SpawnResult.Failed -> {
                        anyNotMissing = true
                        if (isMasterForm) masterAttemptFailed = true
                    }
                }
            }
            if (!anyNotMissing) {
                return runOneShotInternal(listOf(discoverSuBinary(), "-c", PROBE_COMMAND), PROBE_ONESHOT_TIMEOUT_MS).let { raw ->
                    if (raw.missing) SpawnResult.Missing else SpawnResult.Failed
                }
            }
            return SpawnResult.Failed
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
        val stderrThread = Thread({
            drainCapped(process.errorStream, MAX_ERROR_CHARS)
        }, "karchiver-root-stderr")
        stderrThread.isDaemon = true
        readerThread.start()
        stderrThread.start()
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream))
        shellProcess = process
        shellWriter = writer
        shellLines = queue
        val token = HELLO_PREFIX + UUID.randomUUID().toString().replace("-", "")
        try {
            writer.write("printf '\n%s\n' '$token'")
            writer.newLine()
            writer.flush()
        } catch (_: Exception) {
            destroyShellLocked()
            return SpawnResult.Failed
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
                if (line == null || line == SHELL_DEAD) {
                    destroyShellLocked()
                    return SpawnResult.Failed
                }
                if (line.contains(token)) {
                    suBinarySeen = true
                    return SpawnResult.Ready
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
                    val code = parseMarkedExitCode(line, mark)
                    return ExecOutcome.Done(code ?: 1, output.toString())
                }
                if (output.length < MAX_OUTPUT_CHARS) {
                    val room = MAX_OUTPUT_CHARS - output.length
                    if (line.length <= room) {
                        output.append(line).append('\n')
                    } else {
                        output.append(line, 0, room)
                    }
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

    private fun runOneShotInternal(args: List<String>, timeoutMs: Long): OneShotRaw {
        var process: Process? = null
        try {
            try {
                process = ProcessBuilder(args).redirectErrorStream(false).start()
            } catch (_: IOException) {
                return OneShotRaw(MISSING_CODE, "", "", true, false)
            } catch (_: SecurityException) {
                return OneShotRaw(MISSING_CODE, "", "", true, false)
            }
            val active = process ?: return OneShotRaw(MISSING_CODE, "", "", true, false)
            suBinarySeen = true
            val outputDrain = startDrain(active.inputStream, MAX_OUTPUT_CHARS)
            val errorDrain = startDrain(active.errorStream, MAX_ERROR_CHARS)
            val finished = try {
                active.waitFor(timeoutMs.coerceIn(CALL_MIN_TIMEOUT_MS, CALL_MAX_TIMEOUT_MS), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: Exception) {
                false
            }
            if (!finished) {
                destroyOneShot(active)
                outputDrain.join(STREAM_JOIN_MS)
                errorDrain.join(STREAM_JOIN_MS)
                return OneShotRaw(FAILED_CODE, outputDrain.content(), errorDrain.content(), false, true)
            }
            outputDrain.join(STREAM_JOIN_MS)
            errorDrain.join(STREAM_JOIN_MS)
            val code = try {
                active.exitValue()
            } catch (_: Exception) {
                FAILED_CODE
            }
            return OneShotRaw(code, outputDrain.content(), errorDrain.content(), false, false)
        } catch (_: Exception) {
            return OneShotRaw(FAILED_CODE, "", "", false, true)
        } finally {
            destroyOneShot(process)
        }
    }

    private fun isUnsupportedFlag(stdout: String, stderr: String): Boolean {
        val combined = (stdout + "\n" + stderr).lowercase(Locale.US)
        if (combined.contains("--mount-master")) return true
        if (combined.contains("mount-master")) return true
        if (combined.contains("unrecognized option")) return true
        if (combined.contains("unknown option")) return true
        if (combined.contains("invalid option")) return true
        return false
    }

    private fun startDrain(stream: InputStream, cap: Int): DrainHandle {
        val handle = DrainHandle(stream, cap)
        handle.thread.isDaemon = true
        handle.thread.start()
        return handle
    }

    private fun drainCapped(stream: InputStream, cap: Int) {
        var kept = 0
        val buffer = ByteArray(4096)
        try {
            stream.use { input ->
                while (true) {
                    val read = try {
                        input.read(buffer)
                    } catch (_: Exception) {
                        break
                    }
                    if (read < 0) break
                    kept += read
                    if (kept >= cap + 4096) {
                        try {
                            while (input.read(buffer) >= 0) {
                            }
                        } catch (_: Exception) {
                        }
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun destroyOneShot(process: Process?) {
        if (process == null) return
        try {
            if (!process.isAlive) return
            process.destroy()
            if (!process.waitFor(KILL_GRACE_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
            }
        } catch (_: Exception) {
        }
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    override suspend fun stat(path: String): ElevatedEntry? {
        return try {
            if (isFreshNegative()) return null
            val file = File(path)
            val qPath = shellQuote(file.absolutePath)
            when (val outcome = runInteractive("ls -ld -- $qPath 2>/dev/null")) {
                is ExecOutcome.Done -> {
                    noteSuccess()
                    if (outcome.exitCode != 0 || outcome.stdout.isBlank()) return null
                    val symlinks = extractLsSymlinkNames(outcome.stdout)
                    val symlinkDirs = if (symlinks.isNotEmpty() && runShellBool("[ -d $qPath ]")) {
                        symlinks.toSet()
                    } else {
                        emptySet()
                    }
                    val parent = file.parentFile ?: File("/")
                    parseLsLong(parent, outcome.stdout, symlinkDirs = symlinkDirs)
                        .firstOrNull()
                        ?.copy(file = file)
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

    override suspend fun listDetailed(dir: File): List<ElevatedEntry>? {
        return try {
            if (isFreshNegative()) return null
            when (val outcome = runInteractive("ls -lA -- ${shellQuote(dir.absolutePath)} 2>/dev/null")) {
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
            when (val outcome = runInteractive(cmd)) {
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
            when (val outcome = runInteractive("ls -A1 -p -- ${shellQuote(dir.absolutePath)} 2>/dev/null")) {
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
