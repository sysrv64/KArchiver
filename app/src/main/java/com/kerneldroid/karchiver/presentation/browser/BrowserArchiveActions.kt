package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.conflictsAmong
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.topLevelNames
import com.kerneldroid.karchiver.data.uniqueName
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@StringRes
internal fun archiveOpMessageImpl(
    e: Throwable?,
    @StringRes successText: Int,
    @StringRes failureText: Int
): Int {
    val msg = e?.message ?: ""
    return when {
        e == null -> successText
        msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
        msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
        msg.contains("another operation", ignoreCase = true) -> R.string.browser_another_operation
        msg.contains("cancel", ignoreCase = true) -> R.string.browser_cancelled
        else -> failureText
    }
}

internal fun BrowserViewModel.observeTask(taskId: Long, onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        val task = TaskManager.await(taskId)
        invalidateFolderSize(recompute = false)
        refresh()
        val result = when (task.status) {
            TaskStatus.DONE -> Result.success(Unit)
            TaskStatus.CANCELLED -> Result.failure(Exception("Cancelled"))
            else -> Result.failure(Exception(task.message ?: "Operation failed"))
        }
        onDone(result)
        if (progressTaskId.value == taskId) progressTaskId.value = null
    }
}

internal fun BrowserViewModel.startCompressImpl(
    context: Context,
    name: String,
    format: CompressFormat,
    password: String,
    encryptHeader: Boolean,
    destDir: File,
    levelOverride: Int?,
    splitSizeBytes: Long,
    onDone: (Result<Unit>) -> Unit
) {
    val files = selectedFiles()
    if (files.isEmpty()) return
    val safeName = normalizeArchiveName(name, format)
    val effectiveLevel = levelOverride ?: compressionLevelFor(format)
    clearSelection()
    viewModelScope.launch {
        val taken = repository.listNames(destDir, elevationEngine())
        val effectiveTaken = HashSet<String>(taken)
        if (splitSizeBytes > 0L) {
            for (entry in taken) {
                val lastDot = entry.lastIndexOf('.')
                if (lastDot > 0) {
                    val suffix = entry.substring(lastDot + 1)
                    if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) {
                        effectiveTaken.add(entry.substring(0, lastDot))
                    }
                }
            }
        }
        val localConflicts = withContext(Dispatchers.IO) {
            val conflicts = HashSet<String>()
            if (File(destDir, safeName).exists()) conflicts.add(safeName)
            if (splitSizeBytes > 0L) {
                if (File(destDir, "$safeName.001").exists()) conflicts.add(safeName)
                destDir.list()?.forEach { entry ->
                    val lastDot = entry.lastIndexOf('.')
                    if (lastDot > 0) {
                        val suffix = entry.substring(lastDot + 1)
                        if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) {
                            conflicts.add(entry.substring(0, lastDot))
                        }
                    }
                }
            }
            conflicts
        }
        effectiveTaken.addAll(localConflicts)
        val finalName = uniqueName(safeName, effectiveTaken)
        val dest = File(destDir, finalName)
        val startRes = runCatching {
            TaskManager.startCompress(
                context,
                files,
                dest,
                format,
                password.ifEmpty { null },
                _state.value.elevationMode,
                level = effectiveLevel,
                encryptHeader = encryptHeader,
                splitSizeBytes = splitSizeBytes
            )
        }
        startRes.fold(
            onSuccess = { taskId ->
                progressTaskId.value = taskId
                observeTask(taskId, onDone)
            },
            onFailure = { err -> onDone(Result.failure(err)) }
        )
    }
}

private fun isStreamingTarOrSingleArchive(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".tar") ||
        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ||
        lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") ||
        lower.endsWith(".tar.xz") || lower.endsWith(".txz") ||
        lower.endsWith(".tar.zst") || lower.endsWith(".tzst") ||
        lower.endsWith(".tar.lz4") || lower.endsWith(".tlz4") ||
        lower.endsWith(".gz") || lower.endsWith(".bz2") ||
        lower.endsWith(".xz") || lower.endsWith(".zst") || lower.endsWith(".lz4")
}

internal fun BrowserViewModel.startExtractToImpl(
    context: Context,
    file: File,
    destDir: File,
    password: String,
    relaxLimits: Boolean,
    onDone: (Result<Unit>, File) -> Unit
) {
    if (!FormatRegistry.isArchiveFile(file.name)) {
        onDone(Result.failure(IllegalArgumentException("Not archive")), destDir)
        return
    }
    viewModelScope.launch {
        val dest = destDir
        val existing = repository.listNames(dest, elevationEngine())
        val topLevel = if (existing.isEmpty() || isStreamingTarOrSingleArchive(file.name)) {
            emptyList()
        } else {
            val listing = repository.previewArchive(
                file,
                password.ifEmpty { null },
                elevationEngine(),
                _state.value.elevationMode
            )
            topLevelNames(listing.getOrNull()?.entries?.map { it.name } ?: emptyList())
        }
        val conflicts = conflictsAmong(existing, topLevel)
        if (conflicts.isNotEmpty()) {
            pendingExtractDone = onDone
            pendingExtractContext = context.applicationContext
            _conflict.value = ConflictRequest.Extract(
                archive = file,
                password = password,
                topLevel = topLevel,
                destDir = dest,
                existingNames = existing,
                names = conflicts,
                relaxLimits = relaxLimits
            )
            return@launch
        }
        performExtract(context, file, dest, password, null, onDone, relaxLimits)
    }
}

internal fun BrowserViewModel.performExtract(
    context: Context,
    file: File,
    destDir: File,
    password: String,
    onlyNames: List<String>?,
    onDone: (Result<Unit>, File) -> Unit,
    relaxLimits: Boolean = false
) {
    val startRes = runCatching {
        TaskManager.startExtract(
            context,
            file,
            destDir,
            password.ifEmpty { null },
            _state.value.elevationMode,
            onlyNames,
            relaxLimits = relaxLimits
        )
    }
    startRes.fold(
        onSuccess = { taskId ->
            progressTaskId.value = taskId
            observeTask(taskId) { r -> onDone(r, destDir) }
        },
        onFailure = { err -> onDone(Result.failure(err), destDir) }
    )
}

internal fun BrowserViewModel.resolveExtractConflict(
    request: ConflictRequest.Extract,
    policy: ConflictPolicy
) {
    val context = pendingExtractContext
    val done = pendingExtractDone ?: { _, _ -> }
    pendingExtractContext = null
    pendingExtractDone = null
    if (context == null) {
        done(Result.failure(Exception("Extraction context lost")), request.destDir)
        return
    }
    when (policy) {
        ConflictPolicy.REPLACE -> performExtract(
            context, request.archive, request.destDir, request.password, null, done, request.relaxLimits
        )
        ConflictPolicy.SKIP -> {
            val only = request.topLevel.filterNot { request.existingNames.contains(it) }
            if (only.isEmpty()) {
                done(Result.failure(Exception("Nothing to extract")), request.destDir)
                return
            }
            performExtract(
                context, request.archive, request.destDir, request.password, only, done, request.relaxLimits
            )
        }
        ConflictPolicy.KEEP_BOTH -> {
            viewModelScope.launch {
                val archiveStem = nameWithoutArchiveExtension(request.archive.name).ifBlank { "extracted" }
                val isVolumeRoot = volumes.value.any { it.root.absolutePath == request.destDir.absolutePath } ||
                    request.destDir.parentFile == null
                val extractIntoSubfolder = isVolumeRoot ||
                    !request.destDir.name.equals(archiveStem, ignoreCase = true)
                val targetDir = if (extractIntoSubfolder) {
                    val taken = repository.listNames(request.destDir, elevationEngine())
                    File(request.destDir, uniqueName(archiveStem, taken))
                } else {
                    val parent = request.destDir.parentFile ?: request.destDir
                    val taken = repository.listNames(parent, elevationEngine())
                    File(parent, uniqueName(request.destDir.name, taken))
                }
                performExtract(
                    context, request.archive, targetDir, request.password, null, done, request.relaxLimits
                )
            }
        }
    }
}
