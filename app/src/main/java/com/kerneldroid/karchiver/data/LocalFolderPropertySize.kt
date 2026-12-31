package com.kerneldroid.karchiver.data

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Metadata-only ordinary filesystem traversal. Never traverses links or uses another access actor. */
internal data class LocalPropertySize(val bytes: Long, val complete: Boolean) {
    val displayBytes: Long? get() = bytes.takeIf { complete || it > 0L }
}

internal suspend fun localFolderPropertySize(
    root: File,
    maxEntries: Int = 50_000,
    timeoutMs: Long = 10_000L
): LocalPropertySize {
    require(maxEntries > 0 && timeoutMs > 0)
    val context = currentCoroutineContext()
    val started = System.nanoTime()
    var total = 0L
    var count = 0
    var complete = true

    fun stop(): Boolean {
        context.ensureActive()
        if (++count > maxEntries || (System.nanoTime() - started) / 1_000_000L >= timeoutMs) {
            complete = false
            return true
        }
        return false
    }

    try {
        val path = root.toPath()
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return LocalPropertySize(0L, false)
        Files.walkFileTree(path, emptySet<FileVisitOption>(), 256, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (stop()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (stop()) return FileVisitResult.TERMINATE
                if (attrs.isDirectory) complete = false // Maximum descent depth reached.
                if (attrs.isRegularFile) {
                    val size = attrs.size()
                    if (size < 0 || Long.MAX_VALUE - total < size) complete = false
                    else total += size
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                complete = false
                return if (stop()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                context.ensureActive()
                if (exc != null) complete = false
                return FileVisitResult.CONTINUE
            }
        })
    } catch (_: IOException) {
        complete = false
    } catch (_: SecurityException) {
        complete = false
    }
    return LocalPropertySize(total, complete)
}
