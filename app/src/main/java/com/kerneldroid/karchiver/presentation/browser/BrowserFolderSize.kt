package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** A null byte count denotes a directory; a negative one is an unmeasured entry. */
internal data class FolderSizeChild(val file: File, val bytes: Long?, val skipLink: Boolean = false)
internal enum class SizeReadRoute { LOCAL, SCOPED, SAF }

internal data class FolderMeasurement(val bytes: Long, val skipped: Int = 0, val limited: Boolean = false) {
    val exactBytes: Long? get() = bytes.takeIf { skipped == 0 && !limited }
    // An incomplete zero is not proof that a directory is empty.
    val displayBytes: Long? get() = bytes.takeUnless { it == 0L && exactBytes == null }
}

/** Keep a verified lower bound when one item is missing or a walk ends early. */
internal fun FolderMeasurement.plusMeasurement(next: FolderMeasurement): FolderMeasurement {
    val summed = addFolderSizes(bytes, next.bytes)
    return FolderMeasurement(
        bytes = summed ?: bytes,
        skipped = (skipped.toLong() + next.skipped + if (summed == null) 1 else 0)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        limited = limited || next.limited
    )
}

internal fun selectedFileMeasurement(bytes: Long): FolderMeasurement =
    if (bytes < 0L) FolderMeasurement(0L, skipped = 1) else FolderMeasurement(bytes)

internal fun addFolderSizes(total: Long?, next: Long?): Long? {
    if (total == null || next == null || total < 0L || next < 0L || total > Long.MAX_VALUE - next) return null
    return total + next
}

private fun directoryAttributes(path: Path): BasicFileAttributes =
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

private fun localChild(path: Path, stream: DirectoryStream<Path>): FolderSizeChild = try {
    // A secure stream pins the parent descriptor on file systems that support it.
    val stat = if (stream is SecureDirectoryStream<Path>) {
        stream.getFileAttributeView(path.fileName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            .readAttributes()
    } else directoryAttributes(path)
    FolderSizeChild(path.toFile(), if (stat.isDirectory) null else stat.size(),
        stat.isSymbolicLink || !stat.isDirectory && !stat.isRegularFile)
} catch (_: IOException) {
    FolderSizeChild(path.toFile(), -1L)
} catch (_: SecurityException) {
    FolderSizeChild(path.toFile(), -1L)
}

/** Fresh identity is required even to present an old local observation as historical.
 * No directory mtime is used to conclude that its descendants' file lengths are unchanged. */
internal fun localFolderIdentity(root: File): Any? = try {
    val canonical = root.canonicalFile
    val stat = directoryAttributes(canonical.toPath())
    stat.fileKey()?.takeIf { stat.isDirectory }
} catch (_: IOException) { null } catch (_: SecurityException) { null }

private const val MAX_QUEUED_DIRS = 16_384
internal const val FOLDER_SCAN_MEMORY_DIRS = 4_096
internal const val FOLDER_SCAN_WORKERS = 3

/** Only complete direct-local observations can be reused for immediate historical display.
 * The directory paths are scheduling hints; they never authorize a read or skip a fresh stat. */
internal data class FolderScanObservation(
    val measured: FolderMeasurement,
    val directoryHints: Set<String>,
    val usedNonlocal: Boolean
)

private class FolderScanCounter(
    private val maxEntries: Int,
    timeoutMs: Long,
    private val progress: (FolderMeasurement) -> Unit
) {
    private val start = System.nanoTime()
    private val budget = if (timeoutMs > 0) timeoutMs.coerceAtMost(Long.MAX_VALUE / 1_000_000) * 1_000_000 else Long.MAX_VALUE
    private var lastUpdate = start
    private var total = 0L
    private var skipped = 0
    private var seenEntries = 0
    private var limited = false
    private var stopped = false
    private var nonlocal = false
    private val localDirectories = HashSet<Any>()

    @Synchronized fun snapshot() = FolderMeasurement(total, skipped, limited)
    @Synchronized fun usedNonlocal() = nonlocal
    @Synchronized fun markNonlocal() { nonlocal = true }
    @Synchronized fun markSkipped() { skipped++ }
    @Synchronized fun markLimited(stop: Boolean = false) { limited = true; if (stop) stopped = true }

    /** Track identities only within this walk, never across an external mutation. */
    @Synchronized fun admitLocalDirectory(key: Any?): Boolean {
        if (key == null) return true
        if (localDirectories.size >= 65_536 || !localDirectories.add(key)) {
            skipped++
            return false
        }
        return true
    }

    @Synchronized fun canContinue(): Boolean {
        val now = System.nanoTime()
        if (now - lastUpdate >= 200_000_000L) {
            progress(FolderMeasurement(total, skipped, limited))
            lastUpdate = now
        }
        if (now - start >= budget) markLimited(stop = true)
        return !stopped
    }

    @Synchronized fun reserveEntry(): Boolean {
        if (!canContinue()) return false
        if (++seenEntries > maxEntries) {
            markLimited(stop = true)
            return false
        }
        return true
    }

    @Synchronized fun add(bytes: Long): Boolean {
        val next = addFolderSizes(total, bytes)
        if (next == null) {
            skipped++
            return false
        }
        total = next
        return true
    }

    @Synchronized fun discard(bytes: Long) { total -= bytes }
}

private data class MeasuredDirectory(val file: File, val children: List<File>)

/** Fixed workers process independent directories concurrently. A coordinator owns the bounded
 * frontier, so workers cannot deadlock while all try to enqueue more directories. One elevated
 * or SAF listing is allowed at a time; neither Binder nor Root's shell is flooded by workers. */
internal suspend fun scanBrowserFolder(
    root: File,
    routeFor: suspend (File) -> SizeReadRoute,
    readGranted: suspend (File, SizeReadRoute) -> Sequence<FolderSizeChild>?,
    maxEntries: Int = 250_000,
    timeoutMs: Long = 120_000L,
    onProgress: (FolderMeasurement) -> Unit = {},
    priorDirectories: Set<String> = emptySet(),
    parallelism: Int = FOLDER_SCAN_WORKERS,
    onObservation: (FolderScanObservation) -> Unit = {}
): FolderMeasurement {
    val counter = FolderScanCounter(maxEntries, timeoutMs, onProgress)
    val grantedLock = Mutex()
    val hints = LinkedHashSet<String>()
    val workers = parallelism.coerceIn(1, FOLDER_SCAN_WORKERS)

    suspend fun measureDirectory(dir: File): MeasuredDirectory {
        val context = currentCoroutineContext()
        val childDirectories = ArrayList<File>()
        var stream: DirectoryStream<Path>? = null
        var before: BasicFileAttributes? = null
        var accepted = 0L
        try {
            if (!counter.canContinue()) return MeasuredDirectory(dir, emptyList())
            val route = routeFor(dir)
            if (route != SizeReadRoute.LOCAL) counter.markNonlocal()

            fun direct(): Sequence<FolderSizeChild>? {
                // Authorization and canonical identity must be reacquired, even on a warm scan.
                val canonical = try { dir.canonicalFile } catch (_: IOException) { return null }
                    catch (_: SecurityException) { return null }
                if (canonical != dir) throw IOException("Directory identity changed")
                val identity = try { directoryAttributes(dir.toPath()) } catch (_: IOException) { return null }
                    catch (_: SecurityException) { return null }
                if (!identity.isDirectory) throw IOException("Directory replaced")
                val opened = try { Files.newDirectoryStream(dir.toPath()) }
                    catch (_: IOException) { return null } catch (_: SecurityException) { return null }
                stream = opened
                before = identity
                if (!counter.admitLocalDirectory(identity.fileKey())) return emptySequence()
                return opened.asSequence().map { localChild(it, opened) }
            }

            suspend fun granted(): Sequence<FolderSizeChild>? {
                counter.markNonlocal()
                return grantedLock.withLock {
                    context.ensureActive()
                    if (counter.canContinue()) readGranted(dir, route) else null
                }
            }

            val children = when (route) {
                SizeReadRoute.LOCAL -> direct() ?: granted()
                SizeReadRoute.SAF -> granted()
                SizeReadRoute.SCOPED -> granted() ?: direct()?.also { counter.markSkipped() }
            }
            if (children == null) {
                counter.markSkipped()
                return MeasuredDirectory(dir, emptyList())
            }
            val names = if (stream == null) HashSet<String>() else null
            for (entry in children) {
                context.ensureActive()
                if (!counter.reserveEntry()) break
                val (file, bytes, skipLink) = entry
                if (file.parentFile != dir || file.name == "." || file.name == ".." ||
                    names?.add(file.name) == false
                ) { counter.markSkipped(); continue }
                if (skipLink) continue
                if (bytes == null) {
                    if (childDirectories.size < MAX_QUEUED_DIRS) childDirectories.add(file)
                    else counter.markLimited()
                } else if (counter.add(bytes)) accepted += bytes
            }
            // Detect visible replacement/name mutations in the non-snapshot local view.
            // A directory timestamp alone cannot validate its children's contents.
            before?.let { initial ->
                val after = directoryAttributes(dir.toPath())
                if (!after.isDirectory || dir.canonicalFile != dir ||
                    initial.fileKey() != after.fileKey() || initial.lastModifiedTime() != after.lastModifiedTime()
                ) {
                    counter.discard(accepted)
                    accepted = 0L
                    counter.markSkipped()
                    childDirectories.clear()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (before != null) {
                counter.discard(accepted)
                childDirectories.clear()
            }
            counter.markSkipped()
        } finally {
            try { stream?.close() } catch (_: IOException) { /* read-only descriptor */ }
        }
        return MeasuredDirectory(dir, childDirectories)
    }

    suspend fun walk() = coroutineScope {
        val first = try { root.canonicalFile } catch (_: IOException) { root.absoluteFile }
        if (first.path.split('/').any { it == "." || it == ".." }) {
            counter.markSkipped()
            return@coroutineScope
        }
        val new = ArrayDeque<File>()
        val known = ArrayDeque<File>()
        fun enqueue(file: File) {
            if (new.size + known.size >= MAX_QUEUED_DIRS) counter.markLimited()
            else if (file.absolutePath in priorDirectories) known.addLast(file) else new.addLast(file)
        }
        enqueue(first)
        var newerFirst = 0
        fun next(): File = if (new.isNotEmpty() && (known.isEmpty() || newerFirst < 2)) {
            newerFirst++
            new.removeFirst()
        } else {
            newerFirst = 0
            known.removeFirst()
        }
        val tasks = Channel<File>(workers)
        val results = Channel<Result<MeasuredDirectory>>(workers)
        val jobs = List(workers) {
            launch {
                for (dir in tasks) {
                    try {
                        results.send(Result.success(measureDirectory(dir)))
                    } catch (e: CancellationException) {
                        // An independently cancelled provider may throw CancellationException
                        // without cancelling our parent. Unblock the coordinator explicitly.
                        results.trySend(Result.failure(e))
                        throw e
                    }
                }
            }
        }
        var outstanding = 0
        try {
            while (new.isNotEmpty() || known.isNotEmpty() || outstanding > 0) {
                currentCoroutineContext().ensureActive()
                while (outstanding < workers && (new.isNotEmpty() || known.isNotEmpty()) && counter.canContinue()) {
                    tasks.send(next())
                    outstanding++
                }
                if (outstanding == 0) break
                val result = results.receive().getOrThrow()
                outstanding--
                if (hints.size < FOLDER_SCAN_MEMORY_DIRS) hints.add(result.file.absolutePath)
                result.children.forEach(::enqueue)
            }
        } finally {
            tasks.cancel()
            jobs.forEach { it.cancel() }
            results.cancel()
        }
    }

    try {
        if (timeoutMs > 0) {
            if (withTimeoutOrNull(timeoutMs) { walk(); true } == null) counter.markLimited(stop = true)
        } else walk()
    } catch (_: IOException) {
        counter.markSkipped()
    } catch (_: SecurityException) {
        counter.markSkipped()
    }
    val measured = counter.snapshot()
    onObservation(FolderScanObservation(measured, hints.toSet(), counter.usedNonlocal()))
    return measured
}


/** Named archive physical length, unavailable if any part is invalid or overflows. */
internal fun sumArchivePartSizes(parts: List<Long>): Long? =
    if (parts.isEmpty()) null else parts.fold<Long, Long?>(0L) { total, size -> addFolderSizes(total, size) }
