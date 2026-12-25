package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null byte count denotes a directory, not an unmeasured file. */
internal data class FolderSizeChild(val file: File, val bytes: Long?)

/** Missing, negative, and unrepresentable measurements cannot form an exact total. */
internal fun addFolderSizes(total: Long?, next: Long?): Long? {
    if (total == null || next == null || total < 0L || next < 0L || total > Long.MAX_VALUE - next) return null
    return total + next
}

internal suspend fun measureBrowserFolder(
    root: File,
    isScoped: (File) -> Boolean,
    readGranted: suspend (File) -> Sequence<FolderSizeChild>?,
    maxEntries: Int = 50_000,
    timeoutMs: Long = 10_000L
): Long? {
    val context = currentCoroutineContext()
    val deadlineNanos = if (timeoutMs > 0L) System.nanoTime() + timeoutMs * 1_000_000L else Long.MAX_VALUE
    try {
        val stack = ArrayDeque<File>()
        stack.addLast(root.canonicalFile)
        var total = 0L
        var count = 0
        while (stack.isNotEmpty()) {
            context.ensureActive()
            if (System.nanoTime() >= deadlineNanos) return null
            val dir = stack.removeLast()
            val scoped = isScoped(dir)
            // A successful FUSE listing of Android/data can contain only our package and
            // .nomedia. It is not evidence that every package is visible.
            val local = if (scoped) null else dir.listFiles()
            val children = if (local == null) {
                readGranted(dir) ?: return null
            } else {
                local.asSequence().map { child ->
                    val stat = Files.readAttributes(
                        child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                    )
                    FolderSizeChild(child, if (stat.isDirectory) null else stat.size())
                }
            }
            for ((file, bytes) in children) {
                context.ensureActive()
                if (System.nanoTime() >= deadlineNanos) return null
                if (++count > maxEntries || file.parentFile != dir || file.name == "." || file.name == "..") return null
                if (Files.isSymbolicLink(file.toPath())) continue
                if (bytes == null) {
                    // Never let an alias cycle or an entry outside this directory redirect the walk.
                    if (file.canonicalFile != file) return null
                    stack.addLast(file)
                } else {
                    total = addFolderSizes(total, bytes) ?: return null
                }
            }
        }
        return total
    } catch (_: IOException) {
        return null
    } catch (_: SecurityException) {
        return null
    }
}
