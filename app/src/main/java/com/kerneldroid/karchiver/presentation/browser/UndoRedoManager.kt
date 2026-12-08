package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.StatFs
import com.kerneldroid.karchiver.data.FileOpHistory
import com.kerneldroid.karchiver.data.ReversibleFileOp
import com.kerneldroid.karchiver.data.StagedDeleteItem
import com.kerneldroid.karchiver.data.transactionalCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.UUID

internal class UndoRedoManager {

    companion object {
        private const val MAX_FOLDER_SIZE_ENTRIES = 50_000
        private const val MAX_UNDO_STAGE_COPY_BYTES = 128L * 1024L * 1024L
        private const val MIN_CACHE_FREE_HEADROOM_BYTES = 64L * 1024L * 1024L

        // Application-independent IO scope so onCleared() staging purges are never cancelled by viewModelScope teardown.
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private val history = FileOpHistory(onEvict = { evicted ->
        if (evicted is ReversibleFileOp.StageDelete) {
            purgeStagedDelete(evicted.items)
        }
    })

    fun stateFlags(): Pair<Boolean, Boolean> = synchronized(history) {
        history.canUndo to history.canRedo
    }

    fun record(op: ReversibleFileOp) {
        synchronized(history) { history.record(op) }
    }

    fun popUndo(): ReversibleFileOp? = synchronized(history) { history.popUndo() }

    fun pushUndo(op: ReversibleFileOp) {
        synchronized(history) { history.pushUndo(op) }
    }

    fun popRedo(): ReversibleFileOp? = synchronized(history) { history.popRedo() }

    fun pushRedo(op: ReversibleFileOp) {
        synchronized(history) { history.pushRedo(op) }
    }

    fun clear() {
        synchronized(history) { history.clear() }
    }

    suspend fun stageForUndoDelete(appContext: Context?, files: List<File>): List<StagedDeleteItem>? =
        withContext(Dispatchers.IO) {
            val ctx = appContext ?: return@withContext null
            val root = File(ctx.cacheDir, "undo-delete").apply { mkdirs() }
            val staged = ArrayList<StagedDeleteItem>(files.size)
            for (file in files) {
                if (!file.exists()) return@withContext null
                val batchDir = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
                val dst = File(batchDir, file.name)
                val moved = file.renameTo(dst) || run {
                    val neededBytes = estimateSizeCapped(file, MAX_UNDO_STAGE_COPY_BYTES) ?: return@run false
                    val availBytes = runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0L)
                    if (neededBytes > MAX_UNDO_STAGE_COPY_BYTES || availBytes < neededBytes + MIN_CACHE_FREE_HEADROOM_BYTES) {
                        return@run false
                    }
                    runCatching {
                        if (file.isDirectory) {
                            runCatching { transactionalCopy(file, dst); true }.getOrDefault(false) && file.deleteRecursively()
                        } else {
                            file.copyTo(dst, overwrite = true)
                            file.delete()
                        }
                    }.getOrDefault(false)
                }
                if (!moved) {
                    for (prev in staged.asReversed()) {
                        val prevStaged = File(prev.stagedPath)
                        val prevOrig = File(prev.originalPath)
                        runCatching {
                            prevOrig.parentFile?.mkdirs()
                            val restored = prevStaged.renameTo(prevOrig) || run {
                                transactionalCopy(prevStaged, prevOrig)
                                prevStaged.deleteRecursively()
                                true
                            }
                            if (restored) {
                                prevStaged.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                            }
                        }
                    }
                    runCatching { batchDir.deleteRecursively() }
                    return@withContext null
                }
                staged.add(StagedDeleteItem(file.absolutePath, dst.absolutePath))
            }
            staged
        }

    suspend fun restoreStagedDelete(items: List<StagedDeleteItem>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            for (item in items.asReversed()) {
                val src = File(item.stagedPath)
                val dst = File(item.originalPath)
                if (dst.exists()) {
                    error("Target already exists: ${dst.name}")
                }
                dst.parentFile?.mkdirs()
                val restored = src.renameTo(dst) || run {
                    if (src.isDirectory) {
                        src.copyRecursively(dst, overwrite = false) && src.deleteRecursively()
                    } else {
                        src.copyTo(dst, overwrite = false)
                        src.delete()
                    }
                }
                if (!restored) error("Could not restore ${dst.name}")
                src.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
            }
        }
    }

    private fun estimateSizeCapped(target: File, limitBytes: Long): Long? {
        if (!target.isDirectory) return target.length().takeIf { it <= limitBytes }
        var total = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.addLast(target)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val kids = dir.listFiles() ?: return null
            for (kid in kids) {
                if (++count > MAX_FOLDER_SIZE_ENTRIES) return null
                if (runCatching { Files.isSymbolicLink(kid.toPath()) }.getOrDefault(false)) continue
                if (kid.isDirectory) {
                    stack.addLast(kid)
                } else {
                    total += kid.length()
                    if (total > limitBytes) return null
                }
            }
        }
        return total
    }

    private fun purgeStagedDelete(items: List<StagedDeleteItem>) {
        if (items.isEmpty()) return
        cleanupScope.launch {
            for (item in items) {
                val stagedFile = File(item.stagedPath)
                runCatching {
                    if (stagedFile.exists()) {
                        if (stagedFile.isDirectory) stagedFile.deleteRecursively() else stagedFile.delete()
                    }
                    stagedFile.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                }
            }
        }
    }
}
