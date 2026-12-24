package com.kerneldroid.karchiver.presentation.browser

import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.prepareIncomingSave
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class IncomingSaveResult(val source: File, val saved: File?)

/** Reuse the foreground copy service without touching an existing cut/copy selection. */
internal fun BrowserViewModel.saveIncomingArchive(file: File, folder: File) {
    viewModelScope.launch {
        var id: Long? = null
        try {
            val app = checkNotNull(appCtx)
            val save = withContext(Dispatchers.IO) {
                require(FormatRegistry.isArchiveFile(file.name))
                prepareIncomingSave(file, folder, File(app.cacheDir, "incoming"), volumes.value.map { it.root })
            }
            val task = TaskManager.startPaste(
                context = app,
                sources = listOf(save.source),
                destDir = save.directory,
                move = false,
                policy = save.policy,
                existingNames = save.existingNames,
                elevationMode = "off"
            )
            id = task
            progressTaskId.value = task
            when (TaskManager.await(task).status) {
                TaskStatus.DONE -> {
                    invalidateFolderSize(recompute = false)
                    refresh(silent = true)
                    incomingSaveResults.send(IncomingSaveResult(file, save.output))
                }
                TaskStatus.CANCELLED -> Unit
                else -> incomingSaveResults.send(IncomingSaveResult(file, null))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            incomingSaveResults.send(IncomingSaveResult(file, null))
        } finally {
            if (id != null) progressTaskId.compareAndSet(id, null)
        }
    }
}
