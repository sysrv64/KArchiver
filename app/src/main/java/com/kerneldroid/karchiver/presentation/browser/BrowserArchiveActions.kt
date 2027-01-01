package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.archive.isArchiveCancellationMessage
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.archive.ArchivePassword
import com.kerneldroid.karchiver.data.archive.withChars
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.moltMutationMessageRes
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.lowspace.ordinaryArchiveMayExtract
import com.kerneldroid.karchiver.data.lowspace.withMoltOrdinaryExtraction
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.moltOrdinaryExtractionDestinationAllowed
import com.kerneldroid.karchiver.data.conflictsAmong
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.uniqueArchiveOutputName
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
        e is PartialExtraction -> R.string.archive_partial_extraction
        e is MoltMutationDenied -> moltMutationMessageRes(e)
        e is ExtractionDestinationUnavailable -> R.string.archive_destination_uncertain
        e is ExtractionWouldReplaceSource -> R.string.archive_would_replace_source
        e is java.nio.file.FileAlreadyExistsException -> R.string.browser_name_already_exists
        e is com.kerneldroid.karchiver.data.MutationNotAppliedException -> R.string.browser_change_not_verified
        e is CancellationException -> R.string.browser_cancelled
        isArchiveAccessDenied(e) -> R.string.archive_access_unavailable
        msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
        msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
        msg.contains("another operation", ignoreCase = true) -> R.string.browser_another_operation
        isArchiveCancellationMessage(msg) -> R.string.browser_cancelled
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
    val secret = ArchivePassword.fromInput(password)
    viewModelScope.launch {
        val taken = repository.listNames(destDir, elevationEngine())
        val finalName = withContext(Dispatchers.IO) {
            val existing = HashSet(taken)
            destDir.list()?.let { existing.addAll(it) }
            if (File(destDir, safeName).exists()) existing.add(safeName)
            uniqueArchiveOutputName(safeName, format, existing, splitZip = splitSizeBytes > 0L)
        }
        val dest = File(destDir, finalName)
        val startRes = runCatching {
            secret.withChars { chars ->
                TaskManager.startCompress(
                    context,
                    files,
                    dest,
                    format,
                    null,
                    _state.value.elevationMode,
                    level = effectiveLevel,
                    encryptHeader = encryptHeader,
                    splitSizeBytes = splitSizeBytes,
                    passwordChars = chars
                )
            }
        }
        startRes.fold(
            onSuccess = { taskId ->
                progressTaskId.value = taskId
                observeTask(taskId, onDone)
            },
            onFailure = { err -> onDone(Result.failure(err)) }
        )
    }.invokeOnCompletion { secret?.close() }
}

private suspend fun BrowserViewModel.extractionListing(dir: File): DirectoryListingResult = withContext(Dispatchers.IO) {
    val elevated = elevationEngine()
    repository.listDirWithStatus(
        dir, elevated = elevated, elevatedFirst = elevated != null && !dir.isDirectory,
        elevationMode = _state.value.elevationMode
    )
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
    val secret = ArchivePassword.fromInput(password)
    viewModelScope.launch {
        val dest = destDir
        val elevated = elevationEngine()
        val existing = try {
            withContext(Dispatchers.IO) {
                extractionDirectoryEntries(dest, allowNew = true, list = ::extractionListing).mapTo(HashSet()) { it.name }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onDone(Result.failure(e), dest)
            return@launch
        }
        var wouldReplaceSource = false
        val topLevel = if (existing.isEmpty()) {
            emptyList()
        } else {
            val listing = secret.withChars { chars ->
                repository.previewArchiveForConflict(
                    file,
                    elevated = elevated,
                    elevationMode = _state.value.elevationMode,
                    passwordChars = chars
                )
            }
            val error = listing.exceptionOrNull()
            if (error != null) {
                if (relaxLimits && isResourceLimitError(error)) {
                    // Relaxing resource limits is not consent to overwrite unknown files.
                    onDone(Result.failure(ExtractionDestinationUnavailable()), dest)
                    return@launch
                }
                onDone(Result.failure(error), dest)
                return@launch
            }
            val entries = listing.getOrThrow().entries
            wouldReplaceSource = withContext(Dispatchers.IO) { extractionIncludesSource(file, dest, entries) }
            withContext(Dispatchers.Default) { archiveTopLevelNames(entries.map { it.name }) }
        }
        val conflicts = withContext(Dispatchers.Default) { conflictsAmong(existing, topLevel) }
        if (wouldReplaceSource && conflicts.isEmpty()) {
            onDone(Result.failure(ExtractionWouldReplaceSource()), dest)
            return@launch
        }
        if (conflicts.isNotEmpty()) {
            // Never replace a dialog that owns another pending operation/password.
            if (_conflict.value != null) {
                onDone(Result.failure(IllegalStateException("Another file conflict is pending")), dest)
                return@launch
            }
            pendingExtractDone = onDone
            pendingExtractContext = context.applicationContext as? android.app.Application
            _conflict.value = ConflictRequest.Extract(
                archive = file,
                password = secret?.duplicate(),
                topLevel = topLevel,
                destDir = dest,
                existingNames = existing,
                names = conflicts,
                relaxLimits = relaxLimits,
                wouldReplaceSource = wouldReplaceSource
            )
            return@launch
        }
        performExtract(context, file, dest, secret, null, onDone, relaxLimits)
    }.invokeOnCompletion { secret?.close() }
}

internal fun BrowserViewModel.performExtract(
    context: Context,
    file: File,
    destDir: File,
    password: ArchivePassword?,
    onlyNames: List<String>?,
    onDone: (Result<Unit>, File) -> Unit,
    relaxLimits: Boolean = false,
    approvedReplacements: Set<String> = emptySet()
) {
    val secret = password?.duplicate()
    viewModelScope.launch {
        // Conflict and password dialogs can outlive their first journal snapshot.
        // Recheck at the final submit point, not only when rendering the button.
        val allowed = withContext(Dispatchers.IO) {
            val journalDir = context.applicationContext.moltPrivateJournalDirectory()
            val status = LowSpaceZipEngine(journalDir).pendingConflictStatus()
            ordinaryArchiveMayExtract(file, status) && moltOrdinaryExtractionDestinationAllowed(status, destDir, journalDir)
        }
        if (!allowed) {
            onDone(Result.failure(MoltMutationDenied(recoveryPending = true)), destDir)
            return@launch
        }
        val startRes = runCatching {
            secret.withChars { chars ->
                TaskManager.startExtract(
                    context,
                    file,
                    destDir,
                    null,
                    _state.value.elevationMode,
                    onlyNames,
                    relaxLimits = relaxLimits,
                    passwordChars = chars,
                    approvedReplacements = approvedReplacements
                )
            }
        }
        startRes.fold(
            onSuccess = { taskId ->
                progressTaskId.value = taskId
                observeTask(taskId) { r -> onDone(r, destDir) }
            },
            onFailure = { err -> onDone(Result.failure(err), destDir) }
        )
    }.invokeOnCompletion { secret?.close() }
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
        request.password?.close()
        done(Result.failure(Exception("Extraction context lost")), request.destDir)
        return
    }
    when (policy) {
        ConflictPolicy.REPLACE -> try {
            if (request.wouldReplaceSource) {
                done(Result.failure(ExtractionWouldReplaceSource()), request.destDir)
            } else {
                performExtract(context, request.archive, request.destDir, request.password, null, done,
                    request.relaxLimits, approvedReplacements = request.names.toSet())
            }
        } finally {
            request.password?.close()
        }
        ConflictPolicy.SKIP -> {
            viewModelScope.launch {
                val only = try {
                    val listing = request.password.withChars { chars ->
                        repository.previewArchiveForConflict(
                            request.archive,
                            elevated = elevationEngine(),
                            elevationMode = _state.value.elevationMode,
                            passwordChars = chars
                        )
                    }.getOrThrow()
                    withContext(Dispatchers.Default) {
                        availableExtractionEntries(request.destDir, listing.entries, ::extractionListing)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    done(Result.failure(e), request.destDir)
                    return@launch
                }
                if (only.isEmpty()) {
                    done(Result.failure(PartialExtraction()), request.destDir)
                    return@launch
                }
                performExtract(
                    context, request.archive, request.destDir, request.password, only,
                    { result, dest ->
                        done(if (result.isSuccess) Result.failure(PartialExtraction()) else result, dest)
                    }, request.relaxLimits
                )
            }.invokeOnCompletion { request.password?.close() }
        }
        ConflictPolicy.KEEP_BOTH -> {
            viewModelScope.launch {
                val archiveStem = safeExtractionFolderName(request.archive.name)
                val isVolumeRoot = volumes.value.any { it.root.absolutePath == request.destDir.absolutePath } ||
                    request.destDir.parentFile == null
                val extractIntoSubfolder = isVolumeRoot ||
                    !request.destDir.name.equals(archiveStem, ignoreCase = true)
                val parent = if (extractIntoSubfolder) request.destDir else request.destDir.parentFile ?: request.destDir
                val name = if (extractIntoSubfolder) archiveStem else request.destDir.name
                val targetDir = try {
                    val taken = extractionDirectoryEntries(parent, list = ::extractionListing).mapTo(HashSet()) { it.name }
                    val targetName = uniqueName(name, taken)
                    // Reserve before queueing. Even this mkdir can introduce a numbered
                    // sibling in a saved Molt source set; hold ordinary extraction
                    // admission through creation, then let the worker recheck.
                    val target = File(parent, targetName)
                    withMoltOrdinaryExtraction(context.applicationContext.moltPrivateJournalDirectory(), request.archive, target) {
                        repository.createDirectory(parent, targetName, elevationEngine())
                    }.getOrThrow()
                    target
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    done(Result.failure(e), request.destDir)
                    return@launch
                }
                performExtract(
                    context, request.archive, targetDir, request.password, null, done, request.relaxLimits
                )
            }.invokeOnCompletion { request.password?.close() }
        }
    }
}
