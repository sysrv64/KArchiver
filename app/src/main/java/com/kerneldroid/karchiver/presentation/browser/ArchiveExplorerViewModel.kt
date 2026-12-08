package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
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
    val mode: Int = 0
)

data class ExplorerUiState(
    val insidePath: String = "",
    val rows: List<ExplorerRow> = emptyList(),
    val selected: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val isWritable: Boolean = false,
    @StringRes val error: Int? = null,
    @StringRes val passwordPromptError: Int? = null,
    val archiveName: String = ""
)

class ArchiveExplorerViewModel(
    private val archive: File,
    initialPassword: String = "",
    private val repo: FileSystemRepository = FileSystemRepository(),
    elevationMode: String = "off",
    tempDir: File? = null,
    appContext: Context? = null
) : ViewModel() {

    private val appCtx: Context? = appContext?.applicationContext
    private val _state = MutableStateFlow(ExplorerUiState(archiveName = archive.name, isLoading = true))
    val state: StateFlow<ExplorerUiState> = _state

    private var currentPassword: String = initialPassword
    private var elevationMode: String = elevationMode
    private var cachedListing: PreviewListing? = null
    private var pendingPasswordAction: (suspend () -> Unit)? = null
    private var pendingStagingDir: File? = null
    private var safInitJob: Job? = null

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
                repo.safAutoFallback = runCatching { SettingsRepository(ctx).settings.first().safAutoFallback }.getOrDefault(true)
            }
        }
        refresh()
    }

    private suspend fun ensureSafConfigured() {
        safInitJob?.join()
    }

    fun syncConfig(password: String, elevationMode: String) {
        val passwordChanged = password.isNotEmpty() && password != currentPassword
        val elevationChanged = elevationMode != this.elevationMode
        if (passwordChanged) {
            currentPassword = password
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
        viewModelScope.launch {
            doLoad()
        }
    }

    private fun scheduleCleanup(dir: File?) {
        if (dir == null) return
        cleanupScope.launch {
            runCatching { dir.deleteRecursively() }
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
        clearPendingStagingDir()
        val taskId = activeTaskId
        activeTaskId = 0L
        if (taskId > 0L) {
            runCatching {
                if (RustBridge.isLoaded()) {
                    RustBridge.cancelTask(taskId)
                }
            }
        }
        activeOpJob.getAndSet(null)?.cancel()
        if (_state.value.isLoading) {
            _state.value = _state.value.copy(isLoading = false)
        }
    }

    override fun onCleared() {
        cancelActiveOperation()
        super.onCleared()
    }

    fun openDir(path: String) {
        val normalized = normalizeInside(path)
        if (normalized == _state.value.insidePath) return
        val rows = buildRows(normalized, cachedListing)
        _state.value = _state.value.copy(insidePath = normalized, rows = rows, selected = emptySet())
    }

    fun navigateUp(): Boolean {
        val current = _state.value.insidePath
        if (current.isEmpty()) return false
        val trimmed = current.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        val parent = if (idx < 0) "" else trimmed.substring(0, idx + 1)
        val rows = buildRows(parent, cachedListing)
        _state.value = _state.value.copy(insidePath = parent, rows = rows, selected = emptySet())
        return true
    }

    fun toggleSelect(path: String) {
        val current = _state.value.selected
        val updated = if (current.contains(path)) current - path else current + path
        _state.value = _state.value.copy(selected = updated)
    }

    fun clearSelection() {
        if (_state.value.selected.isEmpty()) return
        _state.value = _state.value.copy(selected = emptySet())
    }

    fun dismissError() {
        if (_state.value.error == null) return
        _state.value = _state.value.copy(error = null)
    }

    fun dismissPasswordPrompt() {
        pendingPasswordAction = null
        clearPendingStagingDir()
        if (_state.value.passwordPromptError == null) return
        _state.value = _state.value.copy(passwordPromptError = null)
    }

    fun submitPassword(newPassword: String) {
        currentPassword = newPassword
        _state.value = _state.value.copy(passwordPromptError = null, error = null)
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
        val msg = e.message ?: return false
        return msg.contains("code=2") || msg.contains("ancell", ignoreCase = true)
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
                _state.value = _state.value.copy(isLoading = false, error = fallback)
            }
        }
    }

    private suspend fun <T> runHeavyOp(
        withTaskId: Boolean,
        block: suspend (taskId: Long) -> T
    ): T {
        ensureSafConfigured()
        val taskId = if (withTaskId) nextExplorerTaskId.incrementAndGet() else 0L
        val wl = acquireTimedWakeLock()
        return try {
            coroutineScope {
                val job = coroutineContext[Job]
                activeOpJob.set(job)
                if (taskId > 0L) activeTaskId = taskId
                try {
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
        runCatching {
            if (wl.isHeld) wl.release()
        }
    }

    suspend fun deleteSelected(): Boolean {
        val selected = _state.value.selected.toList()
        if (selected.isEmpty()) return false
        return deletePaths(selected)
    }

    private suspend fun deletePaths(paths: List<String>): Boolean {
        if (paths.isEmpty()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.deleteArchiveEntries(archive, paths, currentPassword.ifEmpty { null }, taskId = taskId)
            }
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(selected = emptySet())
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

    suspend fun renameEntry(from: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty() || clean.contains("/")) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        if (from.isEmpty()) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        val base = normalizeInside(_state.value.insidePath)
        val target = base + clean
        if (target == from) return true
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.renameArchiveEntry(archive, from, target, currentPassword.ifEmpty { null }, taskId = taskId)
            }
            result.fold(
                onSuccess = {
                    doLoad()
                    true
                },
                onFailure = { e ->
                    handleFailure(e, R.string.archive_update_failed) {
                        renameEntry(from, newName)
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
        if (path.isEmpty() || millis <= 0L) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_date)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.setArchiveEntryMeta(archive, path, millis, -1, currentPassword.ifEmpty { null }, taskId = taskId)
            }
            result.fold(
                onSuccess = {
                    doLoad()
                    true
                },
                onFailure = { e ->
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
        if (path.isEmpty() || mode < 0) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_permissions)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.setArchiveEntryMeta(archive, path, -1L, mode, currentPassword.ifEmpty { null }, taskId = taskId)
            }
            result.fold(
                onSuccess = {
                    doLoad()
                    true
                },
                onFailure = { e ->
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

    suspend fun addFiles(sources: List<File>, stagingDirToClean: File? = null) {
        if (sources.isEmpty()) {
            scheduleCleanup(stagingDirToClean)
            return
        }
        clearPendingStagingDir(except = stagingDirToClean)
        _state.value = _state.value.copy(isLoading = true, error = null)
        val dest = _state.value.insidePath
        var keepStaging = false
        try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.addFilesToArchive(archive, sources, dest, currentPassword.ifEmpty { null }, taskId = taskId)
            }
            result.fold(
                onSuccess = {
                    doLoad()
                },
                onFailure = { e ->
                    val kind = if (isCancellationFailure(e)) PasswordErrorKind.NONE else classifyPasswordError(e)
                    if (kind == PasswordErrorKind.REQUIRED || kind == PasswordErrorKind.WRONG) {
                        keepStaging = true
                        pendingStagingDir = stagingDirToClean
                    }
                    handleFailure(e, R.string.archive_update_failed) {
                        addFiles(sources, stagingDirToClean)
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

    suspend fun extractPaths(paths: List<String>, destDir: File): Boolean {
        if (paths.isEmpty()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.extract(
                    archive = archive,
                    destDir = destDir,
                    password = currentPassword.ifEmpty { null },
                    elevated = elevationEngineFor(elevationMode),
                    elevationMode = elevationMode,
                    onlyNames = paths,
                    taskId = taskId
                )
            }
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(isLoading = false)
                    true
                },
                onFailure = { e ->
                    handleFailure(e, R.string.archive_extract_entries_failed) {
                        extractPaths(paths, destDir)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    suspend fun extractSelected(destDir: File): Boolean {
        val selected = _state.value.selected.toList()
        return extractPaths(selected, destDir)
    }

    suspend fun extractAll(destDir: File): Boolean {
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
            val result = runHeavyOp(withTaskId = true) { taskId ->
                repo.extract(
                    archive = archive,
                    destDir = destDir,
                    password = currentPassword.ifEmpty { null },
                    elevated = elevationEngineFor(elevationMode),
                    elevationMode = elevationMode,
                    taskId = taskId
                )
            }
            result.fold(
                onSuccess = {
                    _state.value = _state.value.copy(isLoading = false)
                    true
                },
                onFailure = { e ->
                    handleFailure(e, R.string.archive_extract_archive_failed) {
                        extractAll(destDir)
                    }
                    false
                }
            )
        } catch (_: CancellationException) {
            _state.value = _state.value.copy(isLoading = false)
            false
        }
    }

    private suspend fun doLoad() {
        _state.value = _state.value.copy(isLoading = true, error = null)
        val writable = withContext(Dispatchers.IO) {
            runCatching { archive.isFile && archive.canWrite() }.getOrDefault(false)
        }
        _state.value = _state.value.copy(isWritable = writable)
        ensureSafConfigured()
        val result = repo.previewArchive(archive, currentPassword.ifEmpty { null }, elevationEngineFor(elevationMode), elevationMode)
        result.fold(
            onSuccess = { listing ->
                cachedListing = listing
                val rows = buildRows(_state.value.insidePath, listing)
                _state.value = _state.value.copy(rows = rows, isLoading = false, isWritable = writable, error = null)
            },
            onFailure = { e ->
                handleFailure(e, previewArchiveError(e)) {
                    doLoad()
                }
            }
        )
    }

    private fun normalizeInside(path: String): String {
        val t = normalizeArchiveEntryPath(path)
        if (t.isEmpty()) return ""
        return "$t/"
    }

    private fun buildRows(insidePath: String, listing: PreviewListing?): List<ExplorerRow> {
        if (listing == null) return emptyList()
        val prefix = normalizeInside(insidePath)
        val sizes = HashMap<String, Long>()
        val dirFlags = HashSet<String>()
        val names = HashMap<String, String>()
        val meta = HashMap<String, Pair<Long, Int>>()
        for (entry in listing.entries) {
            val rawSlashes = entry.name.trim().replace('\\', '/')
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
            if (parts.size > 1) {
                dirFlags.add(childPath)
                if (!isDirEntry) {
                    sizes[childPath] = (sizes[childPath] ?: 0L) + entry.size
                }
            } else {
                if (isDirEntry) {
                    dirFlags.add(childPath)
                    if (!sizes.containsKey(childPath)) {
                        sizes[childPath] = 0L
                    }
                } else {
                    if (dirFlags.contains(childPath)) {
                        sizes[childPath] = (sizes[childPath] ?: 0L) + entry.size
                    } else {
                        sizes[childPath] = entry.size
                    }
                }
            }
        }
        return names.map { (path, display) ->
            val isDir = dirFlags.contains(path)
            val entryMeta = meta[path]
            ExplorerRow(
                path = path,
                displayName = display,
                isDir = isDir,
                size = sizes[path] ?: 0L,
                modified = entryMeta?.first ?: 0L,
                mode = entryMeta?.second ?: 0
            )
        }.sortedWith(compareBy<ExplorerRow> { !it.isDir }.thenBy { it.displayName.lowercase() }.thenBy { it.displayName })
    }

    companion object {
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private val nextExplorerTaskId = AtomicLong(1_000_000L)
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

internal fun normalizeArchiveEntryPath(raw: String): String {
    var s = raw.trim().replace('\\', '/')
    while (true) {
        val next = when {
            s.startsWith("./") -> s.removePrefix("./")
            s.startsWith("/") -> s.removePrefix("/")
            else -> s
        }
        if (next == s) break
        s = next
    }
    while (s.contains("/./")) {
        s = s.replace("/./", "/")
    }
    while (s.contains("//")) {
        s = s.replace("//", "/")
    }
    s = s.trimEnd('/')
    while (s.endsWith("/.")) {
        s = s.removeSuffix("/.").trimEnd('/')
    }
    if (s == ".") return ""
    return s
}
