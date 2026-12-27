package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** A null byte count denotes a directory; a negative one is an unmeasured entry. */
internal data class FolderSizeChild(val file: File, val bytes: Long?, val skipLink: Boolean = false)
internal enum class SizeReadRoute { LOCAL, SCOPED, SAF }

internal data class FolderMeasurement(val bytes: Long, val skipped: Int = 0, val limited: Boolean = false) {
    val exactBytes: Long? get() = bytes.takeIf { skipped == 0 && !limited }
}

internal fun addFolderSizes(total: Long?, next: Long?): Long? {
    if (total == null || next == null || total < 0L || next < 0L || total > Long.MAX_VALUE - next) return null
    return total + next
}

private fun localChild(file: File): FolderSizeChild = try {
    val stat = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    FolderSizeChild(file, if (stat.isDirectory) null else stat.size(), stat.isSymbolicLink || stat.isOther)
} catch (_: IOException) {
    FolderSizeChild(file, -1L)
} catch (_: SecurityException) {
    FolderSizeChild(file, -1L)
}

/** Count logical file bytes, not allocated disk blocks. Missing descendants never erase siblings
 * and are never reported as zero-byte files. Breadth-first keeps large subtrees from monopolizing
 * the budget before the shallower files of other public folders have been visited. */
internal suspend fun scanBrowserFolder(
    root: File,
    routeFor: suspend (File) -> SizeReadRoute,
    readGranted: suspend (File, SizeReadRoute) -> Sequence<FolderSizeChild>?,
    maxEntries: Int = 250_000,
    timeoutMs: Long = 120_000L,
    onProgress: (FolderMeasurement) -> Unit = {}
): FolderMeasurement {
    var total = 0L
    var skipped = 0
    var limited = false
    var visited = 0
    var lastUpdate = System.nanoTime()
    val start = lastUpdate
    val budget = if (timeoutMs > 0) timeoutMs.coerceAtMost(Long.MAX_VALUE / 1_000_000) * 1_000_000 else Long.MAX_VALUE
    fun expired(): Boolean {
        val now = System.nanoTime()
        if (now - lastUpdate >= 200_000_000L) {
            onProgress(FolderMeasurement(total, skipped))
            lastUpdate = now
        }
        return now - start >= budget
    }

    suspend fun walk() {
        val context = currentCoroutineContext()
        val first = try { root.canonicalFile } catch (_: IOException) { root.absoluteFile }
        if (first.path.split('/').any { it == "." || it == ".." }) { skipped++; return }
        val pending = ArrayDeque<File>()
        pending.addLast(first)
        while (pending.isNotEmpty()) {
            context.ensureActive()
            if (expired()) { limited = true; break }
            val dir = pending.removeFirst()
            var stream: DirectoryStream<Path>? = null
            try {
                val route = routeFor(dir)
                fun direct(): Sequence<FolderSizeChild>? {
                    // lstat each child once; a wide directory need not allocate every name
                    // before the first progress update or before the entry limit can stop it.
                    // Refuse a known alias instead of falling through to a differently
                    // named provider object. If this UID cannot resolve the path, try a grant.
                    val canonical = try { dir.canonicalFile }
                        catch (_: IOException) { return null } catch (_: SecurityException) { return null }
                    if (canonical != dir) throw IOException("Directory identity changed")
                    val opened = try { Files.newDirectoryStream(dir.toPath()) }
                        catch (_: IOException) { return null } catch (_: SecurityException) { return null }
                    stream = opened
                    return opened.asSequence().map { localChild(it.toFile()) }
                }
                val children = when (route) {
                    SizeReadRoute.LOCAL -> direct() ?: readGranted(dir, route)
                    SizeReadRoute.SAF -> readGranted(dir, route)
                    SizeReadRoute.SCOPED -> readGranted(dir, route) ?: direct()?.also {
                        // FUSE may only expose our own package. Include what this UID really
                        // sees as a lower bound, never as a complete protected directory.
                        skipped++
                    }
                }
                if (children == null) { skipped++; continue }
                val names = if (stream == null) HashSet<String>() else null
                for (entry in children) {
                    context.ensureActive()
                    if (expired() || ++visited > maxEntries) { limited = true; return }
                    val (file, bytes, skipLink) = entry
                    if (file.parentFile != dir || file.name == "." || file.name == ".." ||
                        names?.add(file.name) == false
                    ) { skipped++; continue }
                    if (skipLink) continue
                    if (bytes == null) {
                        // Each backend checks directory identity in its own namespace.
                        if (pending.size < 16_384) pending.addLast(file) else limited = true
                    } else {
                        val next = addFolderSizes(total, bytes)
                        if (next == null) skipped++ else total = next
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A provider can disappear during a scan. Keep readable sibling totals and
                // publish a terminal state, rather than leaving the pull card spinning.
                skipped++
            } finally {
                try { stream?.close() } catch (_: IOException) { /* read-only descriptor */ }
            }
        }
    }
    try {
        // Binder/SAF can suspend inside a single directory. Preserve the accumulated bytes
        // on our own timeout; never consume a caller's navigation/invalidation cancellation.
        if (timeoutMs > 0) {
            if (withTimeoutOrNull(timeoutMs) { walk(); true } == null) limited = true
        } else walk()
    } catch (_: IOException) {
        skipped++
    } catch (_: SecurityException) {
        skipped++
    }
    return FolderMeasurement(total, skipped, limited)
}
