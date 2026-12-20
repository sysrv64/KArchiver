package com.kerneldroid.karchiver.data

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Same-parent rename without granting permission to replace an intervening file. */
internal fun moveToVacantSibling(from: File, to: File): Boolean {
    if (existsLocalNoFollow(to)) throw FileAlreadyExistsException(to.path)
    return try {
        Files.move(from.toPath(), to.toPath())
        true
    } catch (conflict: FileAlreadyExistsException) {
        throw conflict
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/**
 * A completed move must enter the rollback journal even when cancellation
 * arrives during the storage call. Check the caller between moves and leave
 * rollback non-cancellable. Restoring names must not trim existing whitespace.
 */
internal suspend fun performRenameBatch(
    pairs: List<Pair<File, File>>,
    rename: suspend (File, String) -> File
): List<Pair<File, File>> {
    val caller = currentCoroutineContext()
    val sources = HashSet<File>(pairs.size)
    val destinations = HashSet<File>(pairs.size)
    for ((from, to) in pairs) {
        caller.ensureActive()
        require(from.parentFile != null && from.parentFile == to.parentFile) {
            "Batch rename must stay within each source directory"
        }
        require(to.name.isNotEmpty() && to.name != "." && to.name != ".." && '\u0000' !in to.name)
        require(sources.add(from)) { "Repeated batch rename source" }
        require(destinations.add(to)) { "Repeated batch rename target" }
    }
    for (source in sources) {
        var ancestor = source.parentFile
        while (ancestor != null) {
            require(ancestor !in sources) { "Cannot rename a folder and its contents in one batch" }
            ancestor = ancestor.parentFile
        }
    }
    val staged = ArrayList<Triple<File, File, String>>(pairs.size)
    val published = ArrayList<Pair<File, File>>(pairs.size)
    return withContext(NonCancellable) {
        try {
            for ((original, target) in pairs) {
                caller.ensureActive()
                val temp = rename(original, ".karchiver_batch_${UUID.randomUUID()}")
                staged.add(Triple(original, temp, target.name))
            }
            for ((original, temp, name) in staged) {
                caller.ensureActive()
                published.add(original to rename(temp, name))
            }
            published
        } catch (failure: Throwable) {
            // First vacate published targets, which may be original names in a cycle.
            val rollback = ArrayList<Pair<File, File>>(staged.size)
            for ((original, current) in published.asReversed()) {
                runCatching { rename(current, ".karchiver_rb_${UUID.randomUUID()}") }
                    .onSuccess { rollback.add(original to it) }
                    .onFailure { if (it !== failure) failure.addSuppressed(it) }
            }
            for (index in published.size until staged.size) {
                val (original, temp, _) = staged[index]
                rollback.add(original to temp)
            }
            for ((original, temp) in rollback) {
                runCatching { rename(temp, original.name) }
                    .onFailure { if (it !== failure) failure.addSuppressed(it) }
            }
            throw failure
        }
    }
}
