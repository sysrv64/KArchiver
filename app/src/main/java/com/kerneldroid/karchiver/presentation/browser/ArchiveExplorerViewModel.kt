package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.data.archive.ArchivePassword
import com.kerneldroid.karchiver.data.archive.withChars
import android.content.Context
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.IsolatedHandoffMember
import com.kerneldroid.karchiver.data.MAX_ISOLATED_HANDOFF_MEMBERS
import com.kerneldroid.karchiver.data.stageArchiveMembersIsolated
import com.kerneldroid.karchiver.data.runCatchingCancellable
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied
import com.kerneldroid.karchiver.data.lowspace.withMoltFileMutation
import com.kerneldroid.karchiver.data.lowspace.withMoltOrdinaryExtraction
import com.kerneldroid.karchiver.data.archive.moltMutationMessageRes
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ExplorerRow(
    val path: String,
    val displayName: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long = 0L,
    val mode: Int = 0,
    val encrypted: Boolean = false
)

data class ExplorerUiState(
    val insidePath: String = "",
    val rows: List<ExplorerRow> = emptyList(),
    val selected: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val isWritable: Boolean = false,
    @StringRes val error: Int? = null,
    @StringRes val passwordPromptError: Int? = null,
    val archiveName: String = "",
    val editNotice: String? = null,
    val listingAvailable: Boolean = false
)

class ArchiveExplorerViewModel(
    private val archive: File,
    initialPassword: ArchivePassword? = null,
    private val repo: FileSystemRepository = FileSystemRepository(),
    elevationMode: String = "off",
    tempDir: File? = null,
    appContext: Context? = null,
    initialListing: PreviewListing? = null,
    initialNotice: String? = null,
    sortBy: SortBy = SortBy.NAME,
    sortAscending: Boolean = true,
    foldersFirst: Boolean = true
) : ViewModel() {

    private val appCtx = appContext?.applicationContext as? android.app.Application
    private var activeSortBy: SortBy = sortBy
    private var activeSortAscending: Boolean = sortAscending
    private var activeFoldersFirst: Boolean = foldersFirst
    private val _state = MutableStateFlow(
        ExplorerUiState(
            archiveName = archive.name,
            isLoading = initialListing == null,
            editNotice = initialNotice,
            listingAvailable = initialListing != null
        )
    )
    val state: StateFlow<ExplorerUiState> = _state

    // The preview coordinator owns the original. This explorer owns its
    // duplicate, and each in-flight operation borrows a detached snapshot.
    private var configuredPassword = initialPassword
    private var currentPassword: ArchivePassword? = initialPassword?.duplicate()

    fun currentPasswordChars(): CharArray? = currentPassword?.copyChars()

    private fun replacePassword(next: ArchivePassword?) {
        val previous = currentPassword
        currentPassword = next
        previous?.close()
    }
    private var elevationMode: String = elevationMode
    private var cachedListing: PreviewListing? = initialListing
    private var pendingPasswordAction: (suspend () -> Unit)? = null
    private var pendingExtractPassword: CompletableDeferred<Boolean>? = null
    private var pendingStagingDir: File? = null
    private var safInitJob: Job? = null
    private var loadJob: Job? = null
    private var rowsJob: Job? = null
    private var rowsGeneration: Long = 0L

    @Volatile
    private var activeTaskId: Long = 0L
    private val activeOpJob = AtomicReference<Job?>(null)

    init {
        val resolvedTempDir = tempDir ?: appCtx?.cacheDir
        if (resolvedTempDir != null && repo.tempDir == null) {
            repo.tempDir = resolvedTempDir
        }
        val ctx = appCtx
        if (ctx != null) {
            if (repo.tempDir == null) {
                repo.tempDir = ctx.cacheDir
            }
            val grants = SafGrants(ctx)
            if (repo.safBridge == null) {
                repo.safBridge = SafBridge(ctx, grants)
            }
            safInitJob = viewModelScope.launch(Dispatchers.IO) {
                repo.safVolumes = runCatching { loadAppVolumes(ctx) }.getOrDefault(emptyList())
                repo.safPreferredVolumes = runCatching { grants.forcedSaf.first() }.getOrDefault(emptySet())
                val appSettings = runCatching { SettingsRepository(ctx).settings.first() }.getOrNull()
                repo.safAutoFallback = appSettings?.safAutoFallback ?: true
                if (appSettings != null) {
                    repo.elevatedScopes = appSettings.elevatedScopes
                }
            }
        }
        if (initialListing != null) {
            val initialRows = buildRows("", initialListing)
            _state.value = _state.value.copy(rows = initialRows, isLoading = false)
            viewModelScope.launch(Dispatchers.IO) {
                val writable = runCatching { archive.isFile && archive.canWrite() }.getOrDefault(false)
                if (_state.value.listingAvailable) {
                    _state.value = _state.value.copy(isWritable = writable)
                }
            }
        } else {
            refresh()
        }
    }

    private suspend fun ensureSafConfigured() {
        safInitJob?.join()
    }

    fun syncSort(sortBy: SortBy, ascending: Boolean, foldersFirst: Boolean) {
        if (activeSortBy == sortBy && activeSortAscending == ascending && activeFoldersFirst == foldersFirst) {
            return
        }
        activeSortBy = sortBy
        activeSortAscending = ascending
        activeFoldersFirst = foldersFirst
        val listing = cachedListing ?: return
        applyRowsFor(
            insidePath = _state.value.insidePath,
            listing = listing,
            clearSelection = false
        )
    }

    fun syncConfig(password: ArchivePassword?, elevationMode: String) {
        val passwordChanged = password != null && password !== configuredPassword
        val elevationChanged = elevationMode != this.elevationMode
        if (passwordChanged) {
            configuredPassword = password
            replacePassword(password.duplicate())
        }
        if (elevationChanged) {
            this.elevationMode = elevationMode
        }
        if (elevationChanged || (passwordChanged && (cachedListing == null || _state.value.passwordPromptError != null))) {
            _state.value = _state.value.copy(passwordPromptError = null, error = null)
            refresh()
        }
    }

    fun refresh() {
        if (loadJob?.isActive == true || activeOpJob.get() != null || pendingExtractPassword != null) return
        loadJob = viewModelScope.launch {
            try {
                doLoad()
            } finally {
                _state.value = _state.value.copy(isLoading = false)
            }
        }
    }

    private fun scheduleCleanup(dir: File?) {
        if (dir == null) return
        cleanupScope.launch {
            bestEffort { deleteSingle(dir) }
        }
    }

    private fun clearPendingStagingDir(except: File? = null) {
        val prev = pendingStagingDir
        if (prev != null && prev != except) {
            pendingStagingDir = null
            scheduleCleanup(prev)
        }
    }

    fun cancelActiveOperation() {
        pendingPasswordAction = null
        pendingExtractPassword?.complete(false)
        clearPendingStagingDir()
        rowsJob?.cancel()
        rowsGeneration++
        loadJob?.cancel()
        val taskId = activeTaskId
        if (taskId > 0L) {
            bestEffort {
                if (RustBridge.isLoaded()) {
                    RustBridge.cancelTask(taskId)
                }
            }
        }
        activeOpJob.get()?.cancel()
        _state.value = _state.value.copy(passwordPromptError = null)
    }

    override fun onCleared() {
        cancelActiveOperation()
        replacePassword(null)
        configuredPassword = null
    }

    fun openDir(path: String) {
        if (_state.value.isLoading || pendingExtractPassword != null) return
        val normalized = normalizeInside(path)
        if (normalized == _state.value.insidePath) return
        applyRowsFor(
            insidePath = normalized,
            listing = cachedListing,
            clearSelection = true
        )
    }

    /** Handle a committed system Back against the live explorer state. False
     * means we are at the archive root with nothing left to dismiss locally. */
    internal fun consumePreviewBack(): Boolean {
        if (pendingExtractPassword != null) return navigateUp()
        val current = _state.value
        if (!current.isLoading && current.selected.isNotEmpty()) {
            clearSelection()
            return true
        }
        return navigateUp()
    }

    fun navigateUp(): Boolean {
        if (pendingExtractPassword != null) {
            dismissPasswordPrompt()
            return true
        }
        val current = _state.value.insidePath
        if (_state.value.isLoading) {
            if (current.isEmpty() && loadJob?.isActive == true && activeOpJob.get() == null) {
                cancelActiveOperation()
                return false
            }
            return true
        }
        if (current.isEmpty()) return false
        val trimmed = current.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        val parent = if (idx < 0) "" else trimmed.substring(0, idx + 1)
        applyRowsFor(
            insidePath = parent,
            listing = cachedListing,
            clearSelection = true
        )
        return true
    }

    fun toggleSelect(path: String) {
        if (_state.value.isLoading || pendingExtractPassword != null) return
        val current = _state.value.selected
        val updated = if (current.contains(path)) current - path else current + path
        _state.value = _state.value.copy(selected = updated)
    }

    fun setSelection(paths: Set<String>) {
        if (_state.value.isLoading || pendingExtractPassword != null) return
        val valid = _state.value.rows.mapTo(HashSet()) { it.path }
        val filtered = paths.filterTo(LinkedHashSet()) { it in valid }
        if (filtered != _state.value.selected) {
            _state.value = _state.value.copy(selected = filtered)
        }
    }

    @Volatile
    private var lastErrorDetail: String? = null

    fun consumeLastErrorDetail(): String? {
        val out = lastErrorDetail
        lastErrorDetail = null
        return out
    }

    fun clearSelection() {
        if (_state.value.isLoading || pendingExtractPassword != null) return
        if (_state.value.selected.isEmpty()) return
        _state.value = _state.value.copy(selected = emptySet())
    }

    fun dismissError() {
        if (_state.value.error == null) return
        _state.value = _state.value.copy(error = null)
    }

    fun dismissPasswordPrompt() {
        pendingExtractPassword?.complete(false)
        pendingPasswordAction = null
        clearPendingStagingDir()
        if (_state.value.passwordPromptError == null) return
        _state.value = _state.value.copy(passwordPromptError = null)
    }

    fun submitPassword(newPassword: String) {
        replacePassword(ArchivePassword.fromInput(newPassword))
        _state.value = _state.value.copy(passwordPromptError = null, error = null)
        pendingExtractPassword?.let {
            it.complete(true)
            return
        }
        val pending = pendingPasswordAction
        pendingPasswordAction = null
        if (pending != null) {
            viewModelScope.launch {
                pending()
            }
        } else {
            clearPendingStagingDir()
            if (cachedListing == null) {
                refresh()
            }
        }
    }

    private fun isCancellationFailure(e: Throwable): Boolean {
        if (e is CancellationException) return true
        if (e is IsolatedInspectionException) return false
        val msg = e.message ?: return false
        return com.kerneldroid.karchiver.data.archive.isArchiveCancellationMessage(msg)
    }

    private fun handleFailure(
        e: Throwable,
        @StringRes fallback: Int,
        retryAction: (suspend () -> Unit)? = null
    ) {
        if (isCancellationFailure(e)) {
            pendingPasswordAction = null
            _state.value = _state.value.copy(isLoading = false)
            return
        }
        if (e is MoltMutationDenied) {
            pendingPasswordAction = null
            _state.value = _state.value.copy(isLoading = false, error = moltMutationMessageRes(e))
            return
        }
        when (classifyPasswordError(e)) {
            PasswordErrorKind.WRONG -> {
                pendingPasswordAction = retryAction
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = null,
                    passwordPromptError = R.string.browser_wrong_password
                )
            }
            PasswordErrorKind.REQUIRED -> {
                pendingPasswordAction = retryAction
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = null,
                    passwordPromptError = R.string.browser_password_required
                )
            }
            PasswordErrorKind.NONE -> {
                pendingPasswordAction = null
                val msg = e.message.orEmpty()
                val resolvedError = if (isArchiveAccessDenied(e)) {
                    R.string.archive_access_unavailable
                } else if (msg.contains("0x3F", ignoreCase = true) ||
                    msg.contains("disabled key derivation", ignoreCase = true)
                ) {
                    R.string.archive_kdf_disabled_rejected
                } else {
                    fallback
                }
                _state.value = _state.value.copy(isLoading = false, error = resolvedError)
            }
        }
    }

    private suspend fun <T> runHeavyOp(
        withTaskId: Boolean,
        block: suspend (taskId: Long) -> T
    ): T {
        val taskId = if (withTaskId) nextTaskId() else 0L
        val wl = acquireTimedWakeLock()
        return try {
            coroutineScope {
                val job = coroutineContext[Job]
                activeOpJob.set(job)
                if (taskId > 0L) activeTaskId = taskId
                try {
                    ensureSafConfigured()
                    block(taskId)
                } finally {
                    if (taskId > 0L && activeTaskId == taskId) {
                        activeTaskId = 0L
                    }
                    activeOpJob.compareAndSet(job, null)
                }
            }
        } finally {
            releaseWakeLock(wl)
        }
    }

    private fun acquireTimedWakeLock(): PowerManager.WakeLock? {
        val ctx = appCtx ?: return null
        return runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "karchiver:explorer-op").apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        }.getOrNull()
    }

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        if (wl == null) return
        bestEffort {
            if (wl.isHeld) wl.release()
        }
    }

    suspend fun deleteSelected(): Boolean {
        val selected = _state.value.selected.toList()
        if (selected.isEmpty()) return false
        return deletePaths(selected)
    }

    suspend fun deletePaths(paths: List<String>): Boolean {
        if (paths.isEmpty() || operationUnavailable()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            var opTaskId = 0L
            val result = runHeavyOp(withTaskId = true) { taskId ->
                opTaskId = taskId
                withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(archive)) {
                    currentPassword.withChars { chars ->
                        repo.deleteArchiveEntries(archive, paths, taskId = taskId, passwordChars = chars)
                    }
                }
            }
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(selected = emptySet())
                    recordLastEditNotice(opTaskId)
                    doLoad()
                    true
                },
                onFailure = { e ->
                    handleFailure(e, R.string.archive_update_failed) {
                        deletePaths(paths)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    fun clearEditNotice() {
        _state.value = _state.value.copy(editNotice = null)
    }

    private fun recordLastEditNotice(taskId: Long) {
        val notice = com.kerneldroid.karchiver.data.RustBridge.consumeArchiveEditNotice(taskId)
        if (notice != null) {
            _state.value = _state.value.copy(editNotice = notice)
        }
    }

    suspend fun renameEntry(from: String, newName: String): Boolean {
        val clean = newName.trim()
        if (!isArchiveOutputName(clean)) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        if (from.isEmpty()) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        val normalized = normalizeArchiveEntryPath(from)
        if (normalized.isEmpty()) return false
        val target = normalized.substringBeforeLast('/', "").let { if (it.isEmpty()) clean else "$it/$clean" }
        if (target == from) return true
        return renamePath(from, target)
    }

    private fun verifyRenamedEntry(target: String): Boolean {
        val normTarget = normalizeArchiveEntryPath(target)
        val entries = cachedListing?.entries ?: return true
        return entries.any { normalizeArchiveEntryPath(it.name) == normTarget }
    }

    private fun verifyEntryModified(path: String, expectedMillis: Long): Boolean {
        val normPath = normalizeArchiveEntryPath(path)
        val entry = cachedListing?.entries?.firstOrNull { normalizeArchiveEntryPath(it.name) == normPath } ?: return true
        return kotlin.math.abs(entry.modified - expectedMillis) <= 2_000L
    }

    private fun verifyEntryMode(path: String, expectedMode: Int): Boolean {
        val normPath = normalizeArchiveEntryPath(path)
        val entry = cachedListing?.entries?.firstOrNull { normalizeArchiveEntryPath(it.name) == normPath } ?: return true
        if (entry.mode <= 0) return true
        return (entry.mode and 0x1FF) == (expectedMode and 0x1FF)
    }

    private suspend fun renamePath(from: String, target: String): Boolean {
        if (operationUnavailable()) return false
        lastErrorDetail = null
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            var opTaskId = 0L
            val result = runHeavyOp(withTaskId = true) { taskId ->
                opTaskId = taskId
                withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(archive)) {
                    currentPassword.withChars { chars ->
                        repo.renameArchiveEntry(archive, from, target, taskId = taskId, passwordChars = chars)
                    }
                }
            }
            result.fold(
                onSuccess = {
                    recordLastEditNotice(opTaskId)
                    doLoad()
                    if (!verifyRenamedEntry(target)) {
                        lastErrorDetail = "The file name did not change after the operation"
                        false
                    } else {
                        true
                    }
                },
                onFailure = { e ->
                    lastErrorDetail = e.message
                    handleFailure(e, R.string.archive_update_failed) {
                        renamePath(from, target)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    suspend fun setEntryModified(path: String, millis: Long): Boolean {
        if (operationUnavailable()) return false
        lastErrorDetail = null
        if (path.isEmpty() || millis <= 0L) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_date)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            var opTaskId = 0L
            val result = runHeavyOp(withTaskId = true) { taskId ->
                opTaskId = taskId
                withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(archive)) {
                    currentPassword.withChars { chars ->
                        repo.setArchiveEntryMeta(archive, path, millis, -1, taskId = taskId, passwordChars = chars)
                    }
                }
            }
            result.fold(
                onSuccess = {
                    recordLastEditNotice(opTaskId)
                    doLoad()
                    if (!verifyEntryModified(path, millis)) {
                        lastErrorDetail = "The storage accepted the request, but the value did not change"
                        false
                    } else {
                        true
                    }
                },
                onFailure = { e ->
                    lastErrorDetail = e.message
                    handleFailure(e, R.string.archive_update_failed) {
                        setEntryModified(path, millis)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    suspend fun setEntryMode(path: String, mode: Int): Boolean {
        if (operationUnavailable()) return false
        lastErrorDetail = null
        if (path.isEmpty() || mode < 0) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_permissions)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            var opTaskId = 0L
            val result = runHeavyOp(withTaskId = true) { taskId ->
                opTaskId = taskId
                withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(archive)) {
                    currentPassword.withChars { chars ->
                        repo.setArchiveEntryMeta(archive, path, -1L, mode, taskId = taskId, passwordChars = chars)
                    }
                }
            }
            result.fold(
                onSuccess = {
                    recordLastEditNotice(opTaskId)
                    doLoad()
                    if (!verifyEntryMode(path, mode)) {
                        lastErrorDetail = "The storage accepted the request, but the value did not change"
                        false
                    } else {
                        true
                    }
                },
                onFailure = { e ->
                    lastErrorDetail = e.message
                    handleFailure(e, R.string.archive_update_failed) {
                        setEntryMode(path, mode)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    suspend fun addFiles(sources: List<File>, stagingDirToClean: File? = null, dest: String = _state.value.insidePath) {
        if (sources.isEmpty()) {
            scheduleCleanup(stagingDirToClean)
            return
        }
        if (operationUnavailable()) {
            scheduleCleanup(stagingDirToClean)
            return
        }
        clearPendingStagingDir(except = stagingDirToClean)
        if (pendingStagingDir == stagingDirToClean) pendingStagingDir = null
        _state.value = _state.value.copy(isLoading = true, error = null)
        var keepStaging = false
        try {
            var opTaskId = 0L
            val result = runHeavyOp(withTaskId = true) { taskId ->
                opTaskId = taskId
                withMoltFileMutation(appCtx?.moltPrivateJournalDirectory(), listOf(archive)) {
                    currentPassword.withChars { chars ->
                        repo.addFilesToArchive(archive, sources, dest, taskId = taskId, passwordChars = chars)
                    }
                }
            }
            result.fold(
                onSuccess = {
                    recordLastEditNotice(opTaskId)
                    doLoad()
                },
                onFailure = { e ->
                    val kind = if (isCancellationFailure(e)) PasswordErrorKind.NONE else classifyPasswordError(e)
                    if (kind == PasswordErrorKind.REQUIRED || kind == PasswordErrorKind.WRONG) {
                        keepStaging = true
                        pendingStagingDir = stagingDirToClean
                    }
                    handleFailure(e, R.string.archive_update_failed) {
                        addFiles(sources, stagingDirToClean, dest)
                    }
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
        } finally {
            if (!keepStaging && stagingDirToClean != null) {
                if (pendingStagingDir == stagingDirToClean) {
                    pendingStagingDir = null
                }
                scheduleCleanup(stagingDirToClean)
            }
        }
    }

    private fun operationUnavailable(): Boolean =
        _state.value.isLoading || activeOpJob.get() != null || pendingExtractPassword != null

    suspend fun extractPaths(paths: List<String>, destDir: File): Boolean =
        paths.isNotEmpty() && extractWithRetry(paths.toList(), destDir, R.string.archive_extract_entries_failed)

    suspend fun extractSelected(destDir: File): Boolean {
        val selected = _state.value.selected.toList()
        return extractPaths(selected, destDir)
    }

    internal suspend fun transferEntries(paths: List<String>): List<PreviewEntry> {
        val entries = cachedListing?.entries.orEmpty()
        return withContext(Dispatchers.Default) {
            val caller = currentCoroutineContext()
            selectedArchiveEntries(entries, paths) { caller.ensureActive() }
        }
    }

    suspend fun extractAll(destDir: File): Boolean =
        extractWithRetry(null, destDir, R.string.archive_extract_archive_failed)

    /** Only the user-chosen external handoff uses this small-file read path.
     * Ordinary extraction, tree copy and compression retain their mutation owner. */
    @androidx.annotation.RequiresApi(29)
    internal suspend fun stageIsolatedHandoff(paths: List<String>, destDir: File): Boolean =
        withArchivePasswordRetry(R.string.archive_extract_entries_failed) {
            runHeavyOp(withTaskId = false) {
                withMoltOrdinaryExtraction(appCtx?.moltPrivateJournalDirectory(), archive, destDir) {
                    runCatchingCancellable {
                        val cache = appCtx?.cacheDir
                            ?: throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
                        if (paths.isEmpty() || paths.size > MAX_ISOLATED_HANDOFF_MEMBERS) {
                            throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
                        }
                        val entries = cachedListing?.entries
                            ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                        val members = withContext(Dispatchers.Default) {
                            val requested = paths.map(::normalizeArchiveEntryPath)
                            if (requested.any(String::isEmpty) || requested.toSet().size != requested.size) {
                                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                            }
                            val matching = entries.groupBy { normalizeArchiveEntryPath(it.name) }
                            requested.map { path ->
                                val member = matching[path]?.singleOrNull()
                                    ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                                if (member.isDir) throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
                                IsolatedHandoffMember(member.name, path, member.size)
                            }
                        }
                        currentPassword.withChars { chars ->
                            repo.stageArchiveMembersIsolated(
                                archive, members, cache, destDir, chars,
                                elevationEngineFor(elevationMode), elevationMode
                            )
                        }
                    }
                }
            }
        }

    private suspend fun extractWithRetry(paths: List<String>?, destDir: File, @StringRes fallback: Int): Boolean =
        withArchivePasswordRetry(fallback) {
            runHeavyOp(withTaskId = true) { taskId ->
                withMoltOrdinaryExtraction(appCtx?.moltPrivateJournalDirectory(), archive, destDir) {
                    currentPassword.withChars { chars ->
                        repo.extract(
                            archive = archive,
                            destDir = destDir,
                            elevated = elevationEngineFor(elevationMode),
                            elevationMode = elevationMode,
                            onlyNames = paths,
                            taskId = taskId,
                            passwordChars = chars
                        )
                    }
                }
            }
        }

    private suspend fun withArchivePasswordRetry(
        @StringRes fallback: Int,
        operation: suspend () -> Result<Unit>,
    ): Boolean {
        if (operationUnavailable()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        try {
            while (true) {
                val error = operation().exceptionOrNull() ?: return true
                val kind = if (isCancellationFailure(error)) PasswordErrorKind.NONE else classifyPasswordError(error)
                val message = if (error is IsolatedInspectionException) isolatedPreviewError(error.status) else fallback
                if (kind == PasswordErrorKind.NONE) {
                    handleFailure(error, message)
                    return false
                }
                // Resume the original caller, including its staged files and
                // follow-up work, after the password prompt.
                val answer = CompletableDeferred<Boolean>()
                pendingExtractPassword = answer
                handleFailure(error, message)
                val submitted = try { answer.await() } finally { pendingExtractPassword = null }
                if (!submitted) return false
                _state.value = _state.value.copy(isLoading = true, passwordPromptError = null, error = null)
            }
        } catch (_: CancellationException) {
            return false
        } finally {
            pendingExtractPassword = null
            _state.value = _state.value.copy(isLoading = false, passwordPromptError = null)
        }
    }

    private fun applyRowsFor(insidePath: String, listing: PreviewListing?, clearSelection: Boolean) {
        rowsJob?.cancel()
        val gen = ++rowsGeneration
        if ((listing?.entries?.size ?: 0) <= SYNC_BUILD_ROWS_THRESHOLD) {
            val rows = buildRows(insidePath, listing)
            _state.value = if (clearSelection) {
                _state.value.copy(insidePath = insidePath, rows = rows, selected = emptySet())
            } else {
                _state.value.copy(insidePath = insidePath, rows = rows)
            }
            return
        }
        val sortBy = activeSortBy
        val ascending = activeSortAscending
        val foldersFirst = activeFoldersFirst
        _state.value = if (clearSelection) {
            _state.value.copy(insidePath = insidePath, selected = emptySet(), isLoading = true)
        } else {
            _state.value.copy(insidePath = insidePath, isLoading = true)
        }
        rowsJob = viewModelScope.launch {
            val rows = try {
                withContext(Dispatchers.Default) {
                    buildRows(insidePath, listing, sortBy, ascending, foldersFirst)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (oom: OutOfMemoryError) {
                if (gen == rowsGeneration) handleFailure(oom, previewArchiveError(oom))
                return@launch
            }
            if (gen != rowsGeneration) return@launch
            _state.value = _state.value.copy(rows = rows, isLoading = false)
        }
    }

    private suspend fun doLoad() {
        rowsJob?.cancel()
        val gen = ++rowsGeneration
        _state.value = _state.value.copy(isLoading = true, error = null)
        val writable = withContext(Dispatchers.IO) {
            runCatching { archive.isFile && archive.canWrite() }.getOrDefault(false)
        }
        ensureSafConfigured()
        val result = try {
            currentPassword.withChars { chars ->
                repo.previewArchive(
                    archive,
                    elevated = elevationEngineFor(elevationMode),
                    elevationMode = elevationMode,
                    passwordChars = chars
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (oom: OutOfMemoryError) {
            if (gen == rowsGeneration) {
                markPreviewUnavailable()
                handleFailure(oom, previewArchiveError(oom))
            }
            return
        }
        result.fold(
            onSuccess = { listing ->
                if (gen != rowsGeneration) return
                val inside = _state.value.insidePath
                val sortBy = activeSortBy
                val ascending = activeSortAscending
                val foldersFirst = activeFoldersFirst
                val rows = try {
                    withContext(Dispatchers.Default) {
                        buildRows(inside, listing, sortBy, ascending, foldersFirst)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (oom: OutOfMemoryError) {
                    if (gen == rowsGeneration) {
                        markPreviewUnavailable()
                        handleFailure(oom, previewArchiveError(oom))
                    }
                    return
                }
                if (gen != rowsGeneration) return
                cachedListing = listing
                val openNotice = RustBridge.consumeArchiveEditNotice(0L)
                val nextNotice = _state.value.editNotice ?: openNotice
                _state.value = _state.value.copy(
                    rows = rows,
                    selected = _state.value.selected.intersect(rows.map { it.path }.toSet()),
                    isLoading = false,
                    isWritable = writable,
                    error = null,
                    passwordPromptError = null,
                    editNotice = nextNotice,
                    listingAvailable = true
                )
            },
            onFailure = { e ->
                if (gen != rowsGeneration) return@fold
                markPreviewUnavailable()
                handleFailure(e, previewArchiveError(e)) {
                    doLoad()
                }
            }
        )
    }

    private fun markPreviewUnavailable() {
        cachedListing = null
        _state.value = _state.value.copy(
            rows = emptyList(), selected = emptySet(), isWritable = false, listingAvailable = false
        )
    }

    private fun normalizeInside(path: String): String {
        val t = normalizeArchiveEntryPath(path)
        if (t.isEmpty()) return ""
        return "$t/"
    }

    private fun buildRows(
        insidePath: String,
        listing: PreviewListing?,
        sortBy: SortBy = activeSortBy,
        ascending: Boolean = activeSortAscending,
        foldersFirst: Boolean = activeFoldersFirst
    ): List<ExplorerRow> {
        if (listing == null) return emptyList()
        val prefix = normalizeInside(insidePath)
        val sizes = HashMap<String, Long>()
        val dirFlags = HashSet<String>()
        val encryptedFlags = HashSet<String>()
        val names = HashMap<String, String>()
        val meta = HashMap<String, Pair<Long, Int>>()
        for (entry in listing.entries) {
            val rawSlashes = entry.name.replace('\\', '/')
            if (rawSlashes.isEmpty()) continue
            val isDirEntry = entry.isDir || rawSlashes.endsWith("/")
            val clean = normalizeArchiveEntryPath(rawSlashes)
            if (clean.isEmpty()) continue
            if (prefix.isNotEmpty()) {
                if (clean == prefix.trimEnd('/')) continue
                if (!clean.startsWith(prefix)) continue
            }
            val relative = if (prefix.isEmpty()) clean else clean.removePrefix(prefix)
            if (relative.isEmpty()) continue
            val parts = relative.split("/").filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            val first = parts[0]
            val childPath = prefix + first
            names[childPath] = first
            meta[clean] = entry.modified to entry.mode
            if (entry.encrypted) encryptedFlags.add(childPath)
            if (parts.size > 1) {
                dirFlags.add(childPath)
                if (!isDirEntry) {
                    sizes[childPath] = addEntryBytes(sizes[childPath] ?: 0L, entry.size)
                }
            } else {
                if (isDirEntry) {
                    dirFlags.add(childPath)
                    if (!sizes.containsKey(childPath)) {
                        sizes[childPath] = 0L
                    }
                } else {
                    if (dirFlags.contains(childPath)) {
                        sizes[childPath] = addEntryBytes(sizes[childPath] ?: 0L, entry.size)
                    } else {
                        sizes[childPath] = entry.size.coerceAtLeast(0L)
                    }
                }
            }
        }
        val rows = names.map { (path, display) ->
            val isDir = dirFlags.contains(path)
            val entryMeta = meta[path]
            ExplorerRow(
                path = path,
                displayName = display,
                isDir = isDir,
                size = sizes[path] ?: 0L,
                modified = entryMeta?.first ?: 0L,
                mode = entryMeta?.second ?: 0,
                encrypted = encryptedFlags.contains(path)
            )
        }
        val baseComparator: Comparator<ExplorerRow> = when (sortBy) {
            SortBy.NAME -> compareBy<ExplorerRow> { it.displayName.lowercase() }.thenBy { it.displayName }
            SortBy.DATE -> compareBy<ExplorerRow> { it.modified }.thenBy { it.displayName.lowercase() }
            SortBy.SIZE -> compareBy<ExplorerRow> { it.size }.thenBy { it.displayName.lowercase() }
            SortBy.TYPE -> compareBy<ExplorerRow> {
                if (it.isDir) "" else it.displayName.substringAfterLast('.', "").lowercase()
            }.thenBy { it.displayName.lowercase() }
        }
        val ordered = if (ascending) baseComparator else baseComparator.reversed()
        val finalComparator = if (foldersFirst) {
            compareBy<ExplorerRow> { !it.isDir }.then(ordered)
        } else {
            ordered
        }
        return rows.sortedWith(finalComparator)
    }

    companion object {
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val SYNC_BUILD_ROWS_THRESHOLD = 2_000
        private fun nextTaskId(): Long = com.kerneldroid.karchiver.data.KArchiverTaskIdAllocator.next()
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

internal fun normalizeArchiveEntryPath(raw: String): String {
    val path = raw.replace('\\', '/')
    if (path.startsWith('/') || '\u0000' in path ||
        (path.length >= 2 && (path[0] in 'A'..'Z' || path[0] in 'a'..'z') && path[1] == ':')) return ""
    val components = path.split('/')
    if (".." in components) return ""
    return components.filter { it.isNotEmpty() && it != "." }.joinToString("/")
}

/** Match exact path components without scanning every selection for every row. */
internal fun selectedArchiveEntries(
    entries: List<PreviewEntry>,
    paths: List<String>,
    checkActive: () -> Unit = {}
): List<PreviewEntry> {
    if (paths.isEmpty()) return emptyList()
    val selected = HashSet<String>(paths.size)
    for (path in paths) {
        checkActive()
        normalizeArchiveEntryPath(path).takeIf(String::isNotEmpty)?.let(selected::add)
    }
    if (selected.isEmpty()) return emptyList()
    return entries.filter { entry ->
        checkActive()
        val name = normalizeArchiveEntryPath(entry.name)
        if (name in selected) return@filter true
        var slash = name.indexOf('/')
        while (slash >= 0) {
            if (name.substring(0, slash) in selected) return@filter true
            slash = name.indexOf('/', slash + 1)
        }
        false
    }
}
