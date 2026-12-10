package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.conflictsAmong
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.uniqueName
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException

// A successful subset is intentionally not a full-extraction success: the
// caller must keep the original archive when some entries were skipped.
internal class PartialExtraction : Exception("Extraction completed with skipped entries")

internal fun archiveTopLevelNames(names: List<String>): List<String> = names
    .map { normalizeArchiveEntryPath(it) }
    .filter { it.isNotEmpty() }
    .map { it.substringBefore('/') }
    .distinct()

internal fun isArchiveOutputName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' }

internal fun safeExtractionFolderName(name: String): String =
    nameWithoutArchiveExtension(name).takeIf(::isArchiveOutputName) ?: "extracted"

@StringRes
internal fun archiveOpMessageImpl(
    e: Throwable?,
    @StringRes successText: Int,
    @StringRes failureText: Int
): Int {
    val msg = e?.message ?: ""
    return when {
        e == null -> successText
        e is PartialExtraction -> successText
        e is CancellationException -> R.string.browser_cancelled
        msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
        msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
        msg.contains("another operation", ignoreCase = true) -> R.string.browser_another_operation
        msg.contains("cancel", ignoreCase = true) -> R.string.browser_cancelled
        else -> failureText
    }
}

internal fun BrowserViewModel.observeTask(taskId: Long, onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        try {
            val result = try {
                val task = TaskManager.await(taskId)
                invalidateFolderSize(recompute = false)
                refresh()
                when (task.status) {
                    TaskStatus.DONE -> Result.success(Unit)
                    TaskStatus.CANCELLED -> Result.failure(Exception("Cancelled"))
                    else -> Result.failure(Exception(task.message ?: "Operation failed"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            onDone(result)
        } finally {
            if (progressTaskId.value == taskId) progressTaskId.value = null
        }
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
    if (files.isEmpty()) {
        onDone(Result.failure(IllegalArgumentException("No files selected")))
        return
    }
    val safeName = normalizeArchiveName(name, format)
    if (!isArchiveOutputName(name) || !isArchiveOutputName(safeName)) {
        onDone(Result.failure(IllegalArgumentException("Invalid archive name")))
        return
    }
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
        val effectiveTakenLower = effectiveTaken.mapTo(HashSet(effectiveTaken.size)) { it.lowercase(java.util.Locale.ROOT) }
        if (finalName.lowercase(java.util.Locale.ROOT) in effectiveTakenLower) {
            onDone(Result.failure(IllegalStateException("No unused archive name")))
            return@launch
        }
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
        val elevated = elevationEngine()
        val existing = runCatching {
            repository.listDir(
                dest,
                elevated = elevated,
                elevatedFirst = elevated != null && !dest.isDirectory
            ).mapTo(HashSet()) { it.name }
        }.getOrDefault(emptySet())
        val topLevel = if (existing.isEmpty()) {
            emptyList()
        } else {
            val listing = repository.previewArchive(
                file,
                password.ifEmpty { null },
                elevated,
                _state.value.elevationMode
            )
            val error = listing.exceptionOrNull()
            if (error != null) {
                if (relaxLimits && isResourceLimitError(error)) {
                    performExtract(context, file, dest, password, null, onDone, relaxLimits = true)
                    return@launch
                }
                onDone(Result.failure(error), dest)
                return@launch
            }
            archiveTopLevelNames(listing.getOrThrow().entries.map { it.name })
        }
        val conflicts = conflictsAmong(existing, topLevel)
        if (conflicts.isNotEmpty()) {
            pendingExtractDone = onDone
            pendingExtractContext = context.applicationContext as? android.app.Application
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
            viewModelScope.launch {
                val elevated = elevationEngine()
                val listing = repository.previewArchive(
                    request.archive,
                    request.password.ifEmpty { null },
                    elevated,
                    _state.value.elevationMode
                ).getOrNull()
                val only: List<String> = withContext(Dispatchers.Default) {
                    if (listing != null) {
                        val dirEntriesCache = HashMap<String, Map<String, FileItem>>()
                        suspend fun entriesIn(dir: File): Map<String, FileItem> {
                            return dirEntriesCache[dir.absolutePath] ?: run {
                                val items = runCatching {
                                    repository.listDir(
                                        dir,
                                        elevated = elevated,
                                        elevatedFirst = elevated != null && !dir.isDirectory
                                    )
                                }.getOrDefault(emptyList())
                                val map = HashMap<String, FileItem>(items.size)
                                for (item in items) {
                                    map[item.name.lowercase(java.util.Locale.ROOT)] = item
                                }
                                dirEntriesCache[dir.absolutePath] = map
                                map
                            }
                        }
                        val result = ArrayList<String>()
                        for (entry in listing.entries) {
                            if (entry.isDir) continue
                            val norm = normalizeArchiveEntryPath(entry.name)
                            if (norm.isEmpty()) continue
                            val segments = norm.split('/')
                            var currentDir = request.destDir
                            var blocked = false
                            for (i in segments.indices) {
                                val segLower = segments[i].lowercase(java.util.Locale.ROOT)
                                val existingItem = entriesIn(currentDir)[segLower]
                                if (i == segments.lastIndex) {
                                    if (existingItem != null) blocked = true
                                } else {
                                    if (existingItem == null) break
                                    if (!existingItem.isDirectory) {
                                        blocked = true
                                        break
                                    }
                                    currentDir = existingItem.file
                                }
                            }
                            if (!blocked) result.add(norm)
                        }
                        result
                    } else {
                        val existingLower = request.existingNames.mapTo(HashSet()) { it.lowercase(java.util.Locale.ROOT) }
                        request.topLevel.filterNot { existingLower.contains(it.lowercase(java.util.Locale.ROOT)) }
                    }
                }
                if (only.isEmpty()) {
                    done(Result.failure(Exception("Nothing to extract")), request.destDir)
                    return@launch
                }
                performExtract(
                    context, request.archive, request.destDir, request.password, only,
                    { result, dest ->
                        done(if (result.isSuccess) Result.failure(PartialExtraction()) else result, dest)
                    }, request.relaxLimits
                )
            }
        }
        ConflictPolicy.KEEP_BOTH -> {
            viewModelScope.launch {
                val archiveStem = safeExtractionFolderName(request.archive.name)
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
