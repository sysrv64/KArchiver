package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import android.content.Context
import android.os.StatFs
import com.kerneldroid.karchiver.data.FileOpHistory
import com.kerneldroid.karchiver.data.ReversibleFileOp
import com.kerneldroid.karchiver.data.StagedDeleteItem
import com.kerneldroid.karchiver.data.UndoStaging
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.transferCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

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
            var budget = MAX_UNDO_STAGE_COPY_BYTES
            UndoStaging.stage(ctx.cacheDir, files, transferCancellation()) { file ->
                val needed = estimateSizeCapped(file, budget) ?: return@stage false
                val available = runCatching { StatFs(ctx.cacheDir.absolutePath).availableBytes }.getOrDefault(0L)
                if (needed > budget || available < needed + MIN_CACHE_FREE_HEADROOM_BYTES) return@stage false
                budget -= needed
                true
            }
        }

    suspend fun restoreStagedDelete(items: List<StagedDeleteItem>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { UndoStaging.restore(items, transferCancellation()) }
    }

    private fun estimateSizeCapped(target: File, limitBytes: Long): Long? {
        if (runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(false)) return 0L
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
                bestEffort {
                    if (Files.exists(stagedFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        deleteSingle(stagedFile)
                    }
                    stagedFile.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                }
            }
        }
    }
}
