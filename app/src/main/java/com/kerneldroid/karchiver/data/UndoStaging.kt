package com.kerneldroid.karchiver.data

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.UUID

/** One process owns the in-memory history. Startup cleanup must not race it. */
internal object UndoStaging {
    private val session = UUID.randomUUID().toString()

    fun cleanupPreviousSessions(cacheDir: File) {
        File(cacheDir, "undo-delete").listFiles()?.forEach {
            if (it.name != session) deleteSingle(it)
        }
    }

    private class CopyTooLarge : IOException("Not enough space for undo")

    fun stage(
        cacheDir: File,
        files: List<File>,
        isCancelled: () -> Boolean = { false },
        canCopy: (File) -> Boolean
    ): List<StagedDeleteItem>? {
        if (files.any { !existsLocalNoFollow(it) }) return null
        val sources = files.mapTo(HashSet()) { it.absoluteFile.normalize() }
        require(sources.size == files.size) { "Duplicate delete selection" }
        for (file in sources) {
            var parent = file.parentFile
            while (parent != null) {
                require(parent !in sources) { "Select the parent or its child, not both" }
                parent = parent.parentFile
            }
        }
        val root = File(cacheDir, "undo-delete/$session")
        val items = files.map { file ->
            val dst = File(File(root, UUID.randomUUID().toString()), file.name)
            StagedDeleteItem(file.absolutePath, dst.absolutePath)
        }
        try {
            moveBatch(items.map { File(it.originalPath) to File(it.stagedPath) }, isCancelled, canCopy)
        } catch (e: CopyTooLarge) {
            // A permanent-delete fallback is only appropriate after a clean
            // rollback. Never retry a partially rolled back operation.
            if (e.suppressed.isNotEmpty()) throw e
            return null
        } finally {
            removeEmptyParents(items)
        }
        return items
    }

    fun restore(items: List<StagedDeleteItem>, isCancelled: () -> Boolean = { false }) {
        val pairs = items.asReversed().map { File(it.stagedPath) to File(it.originalPath) }
        moveBatch(pairs, isCancelled) { true }
        removeEmptyParents(items)
    }

    private fun removeEmptyParents(items: List<StagedDeleteItem>) {
        for (item in items) {
            val parent = File(item.stagedPath).parentFile ?: continue
            // Non-recursive: a failed rollback may have left a complete backup.
            if (parent.isDirectory) parent.delete()
        }
    }

    private fun moveBatch(
        pairs: List<Pair<File, File>>,
        isCancelled: () -> Boolean,
        canCopy: (File) -> Boolean
    ) {
        val targets = HashSet<File>()
        for ((source, dest) in pairs) {
            checkTransferActive(isCancelled)
            if (!existsLocalNoFollow(source)) throw NoSuchFileException(source.path)
            if (existsLocalNoFollow(dest) || !targets.add(dest.absoluteFile.normalize())) {
                throw FileAlreadyExistsException(dest.path)
            }
        }
        var moved = 0
        try {
            for ((source, dest) in pairs) {
                checkTransferActive(isCancelled)
                moveOne(source, dest, isCancelled, canCopy)
                moved++
            }
        } catch (e: Exception) {
            for (index in moved - 1 downTo 0) {
                val (original, staged) = pairs[index]
                runCatching { moveOne(staged, original, { false }) { true } }
                    .exceptionOrNull()?.let(e::addSuppressed)
            }
            throw e
        }
    }

    private fun moveOne(source: File, dest: File, isCancelled: () -> Boolean, canCopy: (File) -> Boolean) {
        if (tryAtomicMove(source, dest, replaceExisting = false)) return
        if (!canCopy(source)) throw CopyTooLarge()
        transactionalCopy(source, dest, isCancelled, preserveNestedLinks = true, replaceExisting = false)
        if (!deleteSingle(source)) {
            // Keep the completed copy: a recursive deletion may have removed
            // some children already. Do not escalate to another delete.
            throw IOException("Could not finish moving ${source.name}")
        }
    }
}
