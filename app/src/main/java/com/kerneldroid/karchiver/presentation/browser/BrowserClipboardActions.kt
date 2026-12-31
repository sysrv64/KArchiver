package com.kerneldroid.karchiver.presentation.browser

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.canStageForExternal
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.BatchRenameItem
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.ReversibleFileOp
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.OwnProviderLaunchRegistry
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.buildCopyPlan
import com.kerneldroid.karchiver.data.conflictsAmong
import com.kerneldroid.karchiver.data.isStillEmptyFile
import com.kerneldroid.karchiver.data.transferCancellation
import com.kerneldroid.karchiver.data.verifiedCopyTargets
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.extractedOriginalsMayBeDeleted
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied
import com.kerneldroid.karchiver.data.lowspace.moltMutationMayTouch
import com.kerneldroid.karchiver.data.lowspace.withMoltFileMutation
import com.kerneldroid.karchiver.data.trash.TrashEntry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun BrowserViewModel.copySelectionImpl() {
    val files = selectedFiles()
    if (files.isEmpty()) return
    updateClipboard(files to false)
    clearSelection()
}

internal fun BrowserViewModel.cutSelectionImpl() {
    val files = selectedFiles()
    if (files.isEmpty()) return
    val proof = selectionProof()
    val version = clipboardVersion
    val cacheDir = appCtx?.cacheDir ?: repository.tempDir
    if (cacheDir == null) {
        updateClipboard(files to true)
        clearSelection()
        return
    }
    viewModelScope.launch {
        val hasCacheFile = withContext(Dispatchers.IO) {
            files.any { isInsideCacheDir(cacheDir, it) }
        }
        if (hasCacheFile || selectionProof() != proof || clipboardVersion != version) return@launch
        updateClipboard(files to true)
        clearSelectionIfCurrent(proof)
    }
}

internal fun BrowserViewModel.pasteImpl(onDone: (Result<Unit>) -> Unit) {
    val (files, isCut) = clipboard ?: return
    if (pastePreparing || clipboardPasteVersion != null || conflict.value != null) return
    val dest = _state.value.currentDir
    val elevation = _state.value.elevationMode
    val version = clipboardVersion
    pastePreparing = true
    viewModelScope.launch {
        try {
            val existing = repository.listNames(dest, elevationEngineFor(elevation))
            if (clipboardVersion != version || _state.value.elevationMode != elevation) return@launch
            val conflicts = conflictsAmong(existing, files.map { it.name })
            if (conflicts.isNotEmpty()) {
                if (_conflict.value != null) return@launch
                pendingPasteDone = onDone
                _conflict.value = ConflictRequest.Paste(
                    files = files, move = isCut, destDir = dest, existingNames = existing, names = conflicts,
                    clipboardVersion = version, elevationMode = elevation
                )
                return@launch
            }
            performPaste(files, dest, isCut, existing, ConflictPolicy.REPLACE, version, elevation, onDone)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { onDone(Result.failure(e)) }
        finally { pastePreparing = false }
    }
}

internal fun BrowserViewModel.performPaste(
    files: List<File>,
    destDir: File,
    move: Boolean,
    existingNames: Set<String>,
    policy: ConflictPolicy,
    version: Long,
    elevation: String,
    onDone: (Result<Unit>) -> Unit
) {
    if (clipboardVersion != version || clipboardPasteVersion != null || _state.value.elevationMode != elevation) {
        onDone(Result.failure(IllegalStateException("Paste authorization or clipboard changed")))
        return
    }
    val appContext = appCtx
    if (appContext == null) {
        val err = Result.failure<Unit>(IllegalStateException("Context not initialized"))
        onDone(err)
        return
    }
    val plan = buildCopyPlan(files, existingNames, policy, destDir)
    val startRes = runCatching {
        TaskManager.startPaste(
            context = appContext,
            sources = files,
            destDir = destDir,
            move = move,
            policy = policy,
            existingNames = existingNames,
            elevationMode = elevation
        )
    }
    startRes.fold(
        onSuccess = { taskId ->
            clipboardPasteVersion = version
            progressTaskId.value = taskId
            viewModelScope.launch {
                val task = TaskManager.await(taskId)
                val r = when (task.status) {
                    TaskStatus.DONE -> Result.success(Unit)
                    TaskStatus.CANCELLED -> Result.failure(Exception("Cancelled"))
                    else -> Result.failure(Exception(task.message ?: "Operation failed"))
                }
                if (r.isSuccess) {
                    if (plan.isNotEmpty()) {
                        val existingLower = existingNames.mapTo(HashSet(existingNames.size)) { it.lowercase(Locale.ROOT) }
                        val pairs = withContext(Dispatchers.IO) {
                            plan.mapNotNull { item ->
                                val dst = File(destDir, item.destName)
                                val sameFile = runCatching { item.source.canonicalPath == dst.canonicalPath }
                                    .getOrElse { item.source.absolutePath == dst.absolutePath }
                                if (sameFile) return@mapNotNull null
                                if (existingLower.contains(item.destName.lowercase(Locale.ROOT))) return@mapNotNull null
                                item.source to dst
                            }
                        }
                        if (pairs.isNotEmpty()) {
                            recordOp(if (move) ReversibleFileOp.Move(pairs) else ReversibleFileOp.Copy(pairs))
                        }
                    }
                    if (clipboardVersion == version) updateClipboard(null)
                } else {
                    maybeRequestGrant(r, destDir)
                }
                if (clipboardPasteVersion == version) clipboardPasteVersion = null
                invalidateFolderSize(recompute = false)
                refresh()
                if (progressTaskId.value == taskId) progressTaskId.value = null
                onDone(r)
            }
        },
        onFailure = { err ->
            val r = Result.failure<Unit>(err)
            maybeRequestGrant(r, destDir)
            invalidateFolderSize(recompute = false)
            refresh()
            onDone(r)
        }
    )
}

internal fun BrowserViewModel.resolveConflictImpl(policy: ConflictPolicy) {
    val request = _conflict.value ?: return
    _conflict.value = null
    when (request) {
        is ConflictRequest.Paste -> {
            val done = pendingPasteDone ?: {}
            pendingPasteDone = null
            performPaste(
                request.files,
                request.destDir,
                request.move,
                request.existingNames,
                policy,
                request.clipboardVersion,
                request.elevationMode,
                done
            )
        }
        is ConflictRequest.Extract -> resolveExtractConflict(request, policy)
    }
}

internal fun BrowserViewModel.dismissConflictImpl() {
    val previous = _conflict.value
    _conflict.value = null
    if (previous is ConflictRequest.Extract) previous.password?.close()
    pendingPasteDone = null
    pendingExtractDone = null
    pendingExtractContext = null
}

internal fun BrowserViewModel.deleteSelectionImpl(onDone: (Result<Unit>) -> Unit) {
    val files = selectedFiles()
    if (files.isEmpty()) return
    val proof = selectionProof()
    viewModelScope.launch {
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), files) {
            val trash = trashRepo
            val elevated = elevationEngine()
            if (_state.value.trashEnabled && trash != null) {
                val report = trash.trash(files, elevated)
                if (report.trashed.isNotEmpty()) {
                    recordOp(ReversibleFileOp.TrashDelete(report.trashed))
                }
                if (report.isComplete) {
                    Result.success(Unit)
                } else {
                    Result.failure(
                        Exception(
                            appCtx?.getString(
                                R.string.browser_could_not_move_to_trash_list,
                                report.failed.joinToString(", ")
                            )
                        )
                    )
                }
            } else {
                val stage = runCatching { if (elevated == null) undoRedo.stageForUndoDelete(appCtx, files) else null }
                val staged = stage.getOrNull()
                if (stage.isFailure) {
                    Result.failure(stage.exceptionOrNull()!!)
                } else if (staged != null && staged.isNotEmpty()) {
                    recordOp(ReversibleFileOp.StageDelete(staged))
                    appCtx?.let { ctx ->
                        MediaScanHelper.scanPaths(ctx, files.flatMap { listOfNotNull(it.absolutePath, it.parentFile?.absolutePath) })
                    }
                    Result.success(Unit)
                } else {
                    repository.delete(files, elevated).also { res ->
                        if (res.isSuccess) {
                            appCtx?.let { ctx ->
                                MediaScanHelper.scanPaths(ctx, files.flatMap { listOfNotNull(it.absolutePath, it.parentFile?.absolutePath) })
                            }
                        }
                    }
                }
            }
        }
        clearSelectionIfCurrent(proof)
        invalidateFolderSize(recompute = false)
        refresh()
        maybeRequestGrant(r)
        onDone(r)
    }
}

internal fun BrowserViewModel.deleteFilesImpl(files: List<File>, onDone: (Result<Unit>) -> Unit) {
    if (files.isEmpty()) {
        onDone(Result.success(Unit))
        return
    }
    viewModelScope.launch {
        onDone(withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), files) { deleteFilesOnce(files) })
    }
}

private suspend fun BrowserViewModel.deleteFilesOnce(files: List<File>): Result<Unit> {
    val trash = trashRepo
    val elevated = elevationEngine()
    val result = if (_state.value.trashEnabled && trash != null) {
        val report = trash.trash(files, elevated)
        if (report.trashed.isNotEmpty()) {
            recordOp(ReversibleFileOp.TrashDelete(report.trashed))
        }
        if (report.isComplete) Result.success(Unit)
        else Result.failure(Exception("Could not move to Trash"))
    } else {
        val stage = runCatching { if (elevated == null) undoRedo.stageForUndoDelete(appCtx, files) else null }
        val staged = stage.getOrNull()
        if (stage.isFailure) {
            Result.failure(stage.exceptionOrNull()!!)
        } else if (staged != null && staged.isNotEmpty()) {
            recordOp(ReversibleFileOp.StageDelete(staged))
            Result.success(Unit)
        } else {
            repository.delete(files, elevated)
        }
    }
    invalidateFolderSize(recompute = false)
    refresh()
    return result
}

internal enum class ExtractedOriginalCleanup { REMOVED, KEPT, FAILED }

/**
 * The extraction task may finish just as a Molt transaction starts or a saved
 * journal is reactivated. Hold admission through the entire already-authorized
 * cleanup; never remove originals if the journal or their identity is uncertain.
 */
internal fun BrowserViewModel.cleanupExtractedOriginals(
    context: Context,
    plan: ArchiveDeletionPlan,
    onDone: (ExtractedOriginalCleanup) -> Unit,
) {
    val journalDir = context.applicationContext.moltPrivateJournalDirectory()
    viewModelScope.launch {
        var outcome: ExtractedOriginalCleanup? = null
        // Task completion can be observed before its worker releases the
        // reservation. Let that finalizer finish briefly; don't queue deletion
        // behind arbitrary ongoing work or ever wait behind an active Molt.
        for (attempt in 0..4) {
            outcome = CooperativeForeground.withMaintenance {
                val unchanged = withContext(Dispatchers.IO) {
                    val files = plan.unchangedFiles()
                    files.takeIf { extractedOriginalsMayBeDeleted(it, journalDir) }.orEmpty()
                }
                if (unchanged.isEmpty()) {
                    ExtractedOriginalCleanup.KEPT
                } else {
                    try {
                        if (deleteFilesOnce(unchanged).isSuccess) ExtractedOriginalCleanup.REMOVED
                        else ExtractedOriginalCleanup.FAILED
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        ExtractedOriginalCleanup.FAILED
                    }
                }
            }
            if (outcome != null || CooperativeForeground.hasExclusiveWork) break
            if (attempt < 4) delay(25L)
        }
        onDone(outcome ?: ExtractedOriginalCleanup.KEPT)
    }
}

internal fun BrowserViewModel.createFolderImpl(name: String, onDone: (Result<Unit>) -> Unit) {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return
    val parent = _state.value.currentDir
    viewModelScope.launch {
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(File(parent, trimmed))) {
            repository.createDirectory(parent, trimmed, elevationEngine())
        }
        if (r.isSuccess) recordOp(ReversibleFileOp.CreateFolder(File(parent, trimmed)))
        invalidateFolderSize(recompute = false)
        refresh()
        maybeRequestGrant(r)
        onDone(r)
    }
}

internal fun BrowserViewModel.createFileImpl(name: String, onDone: (Result<Unit>) -> Unit) {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return
    val parent = _state.value.currentDir
    viewModelScope.launch {
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(File(parent, trimmed))) {
            repository.createFile(parent, trimmed, elevationEngine())
        }
        if (r.isSuccess) {
            val created = File(parent, trimmed)
            recordOp(ReversibleFileOp.CreateFile(created))
            appCtx?.let { ctx -> MediaScanHelper.scanTree(ctx, created) }
        }
        invalidateFolderSize(recompute = false)
        refresh()
        maybeRequestGrant(r)
        onDone(r)
    }
}

internal fun BrowserViewModel.chmodFileImpl(file: File, mode: Int, onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(file)) {
            repository.chmod(file, mode, elevationEngine())
        }
        refresh()
        onDone(r)
    }
}

internal fun BrowserViewModel.renameFileImpl(file: File, newName: String, onDone: (Result<File>) -> Unit) {
    viewModelScope.launch {
        val paths = listOfNotNull(file, file.parentFile?.let { File(it, newName.trim()) })
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), paths) {
            repository.renameFile(file, newName, elevationEngine())
        }
        r.getOrNull()?.let { renamed ->
            val parent = file.parentFile ?: renamed.parentFile
            if (parent != null && file.name != renamed.name) {
                recordOp(ReversibleFileOp.Rename(parent, file.name, renamed.name))
            }
            appCtx?.let { ctx ->
                MediaScanHelper.scanPaths(ctx, listOfNotNull(file.absolutePath, renamed.absolutePath, parent?.absolutePath))
            }
        }
        refresh()
        onDone(r)
    }
}

internal fun BrowserViewModel.batchRenameImpl(items: List<BatchRenameItem>, onDone: (Result<Int>) -> Unit) {
    val changed = items.filter { it.hasChanged && it.conflict == null }
    if (changed.isEmpty()) {
        onDone(Result.success(0))
        return
    }
    val proof = selectionProof()
    viewModelScope.launch {
        val elevated = elevationEngine()
        val pairs = changed.mapNotNull { entry ->
            val parent = entry.file.parentFile ?: return@mapNotNull null
            entry.file to File(parent, entry.newName.trim())
        }
        val result = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), pairs.flatMap { listOf(it.first, it.second) }) {
            repository.twoPhaseBatchRename(pairs, elevated)
        }
        result.getOrNull()?.takeIf { it.isNotEmpty() }?.let { donePairs ->
            recordOp(ReversibleFileOp.Move(donePairs))
        }
        clearSelectionIfCurrent(proof)
        invalidateFolderSize(recompute = false)
        refresh()
        onDone(result.map { it.size })
    }
}

internal fun BrowserViewModel.setFileModifiedImpl(file: File, millis: Long, onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        val r = withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(file)) {
            repository.setLastModified(file, millis, elevationEngine())
        }
        if (r.isSuccess) {
            refresh()
        }
        onDone(r)
    }
}

internal fun BrowserViewModel.recordOp(op: ReversibleFileOp) {
    undoRedo.record(op)
    syncUndoRedoState()
}

internal fun BrowserViewModel.syncUndoRedoState(bumpRevision: Boolean = true) {
    val (canU, canR) = undoRedo.stateFlags()
    _state.update {
        it.copy(
            canUndo = canU,
            canRedo = canR,
            opRevision = if (bumpRevision) it.opRevision + 1L else it.opRevision
        )
    }
}

private suspend fun BrowserViewModel.destAlreadyExists(
    dst: File,
    elevated: ElevatedFS?
): Boolean = withContext(Dispatchers.IO) {
    if (runCatching { Files.exists(dst.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrElse { dst.exists() }) {
        return@withContext true
    }
    if (elevated != null && repository.canUseElevatedForPath(dst.absolutePath, write = false)) {
        if (runCatching { elevated.stat(dst.absolutePath) }.getOrNull() != null) return@withContext true
    }
    val parent = dst.parentFile
    val bridge = repository.safBridge
    if (parent != null && bridge != null && repository.safAutoFallback) {
        val safItems = runCatching { bridge.itemsFor(parent, repository.safVolumes) }.getOrNull()
        if (safItems?.any { it.name.equals(dst.name, ignoreCase = true) } == true) {
            return@withContext true
        }
    }
    false
}

private suspend fun BrowserViewModel.executeMovePairs(
    pairs: List<Pair<File, File>>,
    elevated: ElevatedFS?
): Result<Unit> {
    if (pairs.isEmpty()) return Result.success(Unit)
    val allSameParent = pairs.size > 1 && pairs.all { (src, dst) ->
        src.parentFile != null && src.parentFile == dst.parentFile
    }
    if (allSameParent) {
        return repository.twoPhaseBatchRename(pairs, elevated).map { }
    }
    var failed: Throwable? = null
    for ((src, dst) in pairs) {
        val res = if (src.parentFile == dst.parentFile) {
            repository.renameExact(src, dst.name, elevated).map { }
        } else if (destAlreadyExists(dst, elevated)) {
            Result.failure(java.nio.file.FileAlreadyExistsException(dst.absolutePath))
        } else {
            repository.moveExact(src, dst, elevated)
        }
        if (res.isFailure) failed = res.exceptionOrNull()
    }
    return if (failed == null) Result.success(Unit) else Result.failure(failed)
}

/** Undo/redo can move, overwrite or delete previously recorded paths. */
private fun ReversibleFileOp.moltMutationTargets(): List<File> = when (this) {
    is ReversibleFileOp.Rename -> listOf(File(parent, oldName), File(parent, newName))
    is ReversibleFileOp.CreateFolder -> listOf(dir)
    is ReversibleFileOp.CreateFile -> listOf(file)
    is ReversibleFileOp.Move -> pairs.flatMap { listOf(it.first, it.second) }
    is ReversibleFileOp.Copy -> pairs.map { it.second }
    is ReversibleFileOp.TrashDelete -> entries.flatMap { listOf(File(it.storedPath), File(it.originalPath)) }
    is ReversibleFileOp.StageDelete -> items.flatMap { listOf(File(it.stagedPath), File(it.originalPath)) }
}

private suspend fun BrowserViewModel.moltMayMutateHistory(op: ReversibleFileOp): Boolean {
    val journalDir = appCtx?.moltPrivateJournalDirectory() ?: return false
    return withContext(Dispatchers.IO) {
        moltMutationMayTouch(LowSpaceZipEngine(journalDir).pendingConflictStatus(), op.moltMutationTargets(), journalDir)
    }
}

internal fun BrowserViewModel.undoImpl(onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        val admitted = CooperativeForeground.withDirectMutation {
            undoRedoMutex.withLock {
                val op = undoRedo.popUndo() ?: return@withLock
                if (!moltMayMutateHistory(op)) {
                    undoRedo.pushUndo(op)
                    syncUndoRedoState()
                    onDone(Result.failure(MoltMutationDenied(recoveryPending = true)))
                    return@withLock
                }
                syncUndoRedoState()
                val elevated = elevationEngine()
                var redoOp: ReversibleFileOp = op
                val r: Result<Unit> = when (op) {
                    is ReversibleFileOp.Rename -> {
                        val current = File(op.parent, op.newName)
                        repository.renameExact(current, op.oldName, elevated).map { }
                    }
                    is ReversibleFileOp.CreateFolder -> {
                        val kids: List<File>? = withContext(Dispatchers.IO) {
                            val direct = op.dir.listFiles()?.toList()
                            if (direct != null) {
                                direct
                            } else if (elevated != null && repository.canUseElevatedForPath(op.dir.absolutePath, write = false)) {
                                elevated.listFiles(op.dir)
                            } else {
                                null
                            }
                        }
                        if (kids != null && kids.isEmpty()) {
                            repository.delete(listOf(op.dir), elevated)
                        } else {
                            Result.failure(IllegalStateException("Folder is not empty or unreadable"))
                        }
                    }
                    is ReversibleFileOp.CreateFile -> {
                        if (withContext(Dispatchers.IO) { isStillEmptyFile(op.file) }) {
                            repository.delete(listOf(op.file), elevated)
                        } else {
                            Result.failure(IllegalStateException("File has changed or is unreadable"))
                        }
                    }
                    is ReversibleFileOp.Move -> {
                        val reversedPairs = op.pairs.asReversed().map { (origSrc, movedDst) -> movedDst to origSrc }
                        executeMovePairs(reversedPairs, elevated)
                    }
                    is ReversibleFileOp.Copy -> {
                        val checked = withContext(Dispatchers.IO) {
                            runCatching { verifiedCopyTargets(op.pairs, transferCancellation()) }
                        }
                        checked.fold(
                            onSuccess = { created ->
                                if (created.isEmpty()) Result.success(Unit) else repository.delete(created, elevated)
                            },
                            onFailure = { Result.failure(it) }
                        )
                    }
                    is ReversibleFileOp.TrashDelete -> {
                        val trash = trashRepo
                        if (trash == null) {
                            Result.failure(IllegalStateException("Trash unavailable"))
                        } else {
                            var failed: Throwable? = null
                            val updatedEntries = ArrayList<TrashEntry>(op.entries.size)
                            for (entry in op.entries.asReversed()) {
                                val res = trash.restore(entry, elevated)
                                res.fold(
                                    onSuccess = { restoredFile ->
                                        updatedEntries.add(entry.copy(originalPath = restoredFile.absolutePath))
                                    },
                                    onFailure = { err ->
                                        updatedEntries.add(entry)
                                        failed = err
                                    }
                                )
                            }
                            if (failed == null) {
                                redoOp = ReversibleFileOp.TrashDelete(updatedEntries.asReversed())
                                Result.success(Unit)
                            } else {
                                Result.failure(failed)
                            }
                        }
                    }
                    is ReversibleFileOp.StageDelete -> undoRedo.restoreStagedDelete(op.items)
                }
                if (r.isSuccess) undoRedo.pushRedo(redoOp) else undoRedo.pushUndo(op)
                syncUndoRedoState()
                invalidateFolderSize(recompute = false)
                refresh()
                onDone(r)
            }
        }
        if (admitted == null) onDone(Result.failure(MoltMutationDenied(recoveryPending = false)))
    }
}

internal fun BrowserViewModel.redoImpl(onDone: (Result<Unit>) -> Unit) {
    viewModelScope.launch {
        val admitted = CooperativeForeground.withDirectMutation {
            undoRedoMutex.withLock {
                val op = undoRedo.popRedo() ?: return@withLock
                if (!moltMayMutateHistory(op)) {
                    undoRedo.pushRedo(op)
                    syncUndoRedoState()
                    onDone(Result.failure(MoltMutationDenied(recoveryPending = true)))
                    return@withLock
                }
                syncUndoRedoState()
                val elevated = elevationEngine()
                val r: Result<Unit> = when (op) {
                    is ReversibleFileOp.Rename -> {
                        val current = File(op.parent, op.oldName)
                        repository.renameExact(current, op.newName, elevated).map { }
                    }
                    is ReversibleFileOp.CreateFolder -> {
                        val parent = op.dir.parentFile ?: _state.value.currentDir
                        repository.createDirectory(parent, op.dir.name, elevated)
                    }
                    is ReversibleFileOp.CreateFile -> {
                        val parent = op.file.parentFile ?: _state.value.currentDir
                        repository.createFile(parent, op.file.name, elevated)
                    }
                    is ReversibleFileOp.Move -> executeMovePairs(op.pairs, elevated)
                    is ReversibleFileOp.Copy -> {
                        var failed: Throwable? = null
                        for ((origSrc, createdDst) in op.pairs) {
                            val res = if (destAlreadyExists(createdDst, elevated)) {
                                Result.failure(java.nio.file.FileAlreadyExistsException(createdDst.absolutePath))
                            } else {
                                repository.copyExact(origSrc, createdDst, elevated)
                            }
                            if (res.isFailure) failed = res.exceptionOrNull()
                        }
                        if (failed == null) Result.success(Unit) else Result.failure(failed)
                    }
                    is ReversibleFileOp.TrashDelete -> {
                        val trash = trashRepo
                        if (trash == null) {
                            Result.failure(IllegalStateException("Trash unavailable"))
                        } else {
                            val files = op.entries.map { File(it.originalPath) }.filter { elevated != null || it.exists() }
                            val report = trash.trash(files, elevated)
                            if (report.isComplete) {
                                undoRedo.pushUndo(ReversibleFileOp.TrashDelete(report.trashed))
                                syncUndoRedoState()
                                invalidateFolderSize(recompute = false)
                                refresh()
                                onDone(Result.success(Unit))
                                return@withLock
                            } else {
                                Result.failure(Exception("Could not move to Trash"))
                            }
                        }
                    }
                    is ReversibleFileOp.StageDelete -> {
                        val files = op.items.map { File(it.originalPath) }.filter { elevated != null || it.exists() }
                        val restaged = runCatching { undoRedo.stageForUndoDelete(appCtx, files) }.getOrNull()
                        if (restaged != null && restaged.isNotEmpty()) {
                            undoRedo.pushUndo(ReversibleFileOp.StageDelete(restaged))
                            syncUndoRedoState()
                            invalidateFolderSize(recompute = false)
                            refresh()
                            onDone(Result.success(Unit))
                            return@withLock
                        } else {
                            Result.failure(Exception("Could not redo delete"))
                        }
                    }
                }
                if (r.isSuccess) undoRedo.pushUndo(op) else undoRedo.pushRedo(op)
                syncUndoRedoState()
                invalidateFolderSize(recompute = false)
                refresh()
                onDone(r)
            }
        }
        if (admitted == null) onDone(Result.failure(MoltMutationDenied(recoveryPending = false)))
    }
}

internal fun BrowserViewModel.openFileImpl(context: Context, file: File) {
    viewModelScope.launch {
        val isDir = withContext(Dispatchers.IO) { file.isDirectory }
        if (isDir) {
            navigateTo(file)
            return@launch
        }
        if (FormatRegistry.isArchiveFile(file.name)) return@launch
        recordInteraction(file)
        val useDefaultTextEditor = runCatching {
            SettingsRepository(context.applicationContext).settings.first().useKarchiverTextDefault
        }.getOrDefault(false)
        if (FormatRegistry.isTextFile(file.name) && useDefaultTextEditor) {
            launchDefaultTextEditor(context, file)
            return@launch
        }
        val canRead = withContext(Dispatchers.IO) { file.canRead() }
        if (canRead) {
            val treatAsPlainText = withContext(Dispatchers.IO) {
                FormatRegistry.isUnrecognizedFile(file.name) && FormatRegistry.isPlainTextFileCandidate(file, maxBytes = Long.MAX_VALUE)
            }
            if (treatAsPlainText && useDefaultTextEditor) {
                launchDefaultTextEditor(context, file)
                return@launch
            }
            if (shareFile(context, file, originalFile = file, treatAsPlainText = treatAsPlainText)) return@launch
        }
        if (!withContext(Dispatchers.IO) { canStageForExternal(context, file) }) return@launch
        val staged = repository.stageForOpen(file, elevationEngine()).getOrNull() ?: return@launch
        val stagedPlainText = withContext(Dispatchers.IO) {
            FormatRegistry.isUnrecognizedFile(staged.name) && FormatRegistry.isPlainTextFileCandidate(staged)
        }
        if (stagedPlainText && useDefaultTextEditor) {
            withContext(Dispatchers.IO) { ShareStaging.discard(context.cacheDir, staged) }
            launchDefaultTextEditor(context, file)
            return@launch
        }
        if (!shareFile(context, staged, originalFile = file, treatAsPlainText = stagedPlainText)) {
            withContext(Dispatchers.IO) { ShareStaging.discard(context.cacheDir, staged) }
        }
    }
}

private fun launchDefaultTextEditor(context: Context, file: File) {
    val intent = KArchiverTextRuntime.createLaunchIntent(
        context,
        TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
    ).apply {
        if (context !is android.app.Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    context.startActivity(intent)
}

private fun shareFile(
    context: Context,
    file: File,
    originalFile: File = file,
    treatAsPlainText: Boolean = false
): Boolean {
    val ext = file.extension.lowercase()
    val rawMime = FormatRegistry.forExtension(ext).mime
    val mime = if (rawMime == "application/octet-stream" && (FormatRegistry.isTextFile(file.name) || treatAsPlainText)) {
        "text/plain"
    } else {
        rawMime
    }
    val uri = try {
        safeFileProviderUri(context, file)
    } catch (_: Exception) {
        return false
    }
    OwnProviderLaunchRegistry.register(
        uri.toString(),
        TextDocumentSource.LocalFile(originalFile.absolutePath, TextAccessMode.LOCAL_WRITABLE)
    )
    val excluded = arrayOf(ComponentName(context.packageName, "com.kerneldroid.karchiver.MainActivity"))
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is android.app.Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    try {
        val chooser = Intent.createChooser(intent, file.name).apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded)
        }
        context.startActivity(chooser)
        return true
    } catch (_: Exception) {
        val fallback = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            val chooser = Intent.createChooser(fallback, file.name).apply {
                putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded)
            }
            context.startActivity(chooser)
            return true
        } catch (_: Exception) {
        }
    }
    return false
}
