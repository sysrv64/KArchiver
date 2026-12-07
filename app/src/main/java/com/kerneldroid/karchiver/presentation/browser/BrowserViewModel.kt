package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.BatchRenameItem
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FileOpHistory
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.ReversibleFileOp
import com.kerneldroid.karchiver.data.StagedDeleteItem
import com.kerneldroid.karchiver.data.buildCopyPlan
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.compressionLevel
import com.kerneldroid.karchiver.data.defaultCompressFormatEnum
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.conflictsAmong
import com.kerneldroid.karchiver.data.topLevelNames
import com.kerneldroid.karchiver.data.uniqueName
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.isRarArchive
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.search.DeepSearch
import com.kerneldroid.karchiver.data.search.SearchOptions
import com.kerneldroid.karchiver.data.search.matchesSearch
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import com.kerneldroid.karchiver.data.search.requiresDeepSearch
import com.kerneldroid.karchiver.data.search.scanRecents
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.archive.ArchiveTask
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.TestReport
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.watch.DirectoryWatcher
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.VolumeMonitor
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.data.trash.TrashRepository
import com.kerneldroid.karchiver.presentation.storage.deepestVolumeFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class ViewMode { LIST, GRID }

private const val SEARCH_DEBOUNCE_MILLIS = 300L

data class SearchSettings(
    val searchInContent: Boolean = false,
    val searchInArchives: Boolean = true,
    val caseSensitive: Boolean = false,
    val maxScanMb: Int = 5
)

data class ArchivePreviewUiState(
    val file: File? = null,
    val isLoading: Boolean = false,
    val listing: PreviewListing? = null,
    @StringRes val error: Int? = null,
    val passwordUsed: String = ""
)

data class VerifyUiState(
    val file: File? = null,
    val isLoading: Boolean = false,
    val report: TestReport? = null,
    @StringRes val error: Int? = null,
    val passwordUsed: String = ""
)

sealed interface ConflictRequest {
    val destDir: File
    val existingNames: Set<String>
    val names: List<String>

    data class Paste(
        val files: List<File>,
        val move: Boolean,
        override val destDir: File,
        override val existingNames: Set<String>,
        override val names: List<String>
    ) : ConflictRequest

    data class Extract(
        val archive: File,
        val password: String,
        val topLevel: List<String>,
        override val destDir: File,
        override val existingNames: Set<String>,
        override val names: List<String>,
        val relaxLimits: Boolean = false
    ) : ConflictRequest
}

data class FolderSizeState(
    val path: String = "",
    val bytes: Long? = null,
    val isCalculating: Boolean = false
)

data class BrowserUiState(
    val currentDir: File = Environment.getExternalStorageDirectory(),
    val items: List<FileItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val sortBy: SortBy = SortBy.NAME,
    val typeFilter: TypeFilter = TypeFilter.ALL,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val opRevision: Long = 0L,
    val ascending: Boolean = true,
    val viewMode: ViewMode = ViewMode.LIST,
    val query: String = "",
    val favorites: Set<String> = emptySet(),
    val hideHidden: Boolean = false,
    val foldersFirst: Boolean = true,
    val trashEnabled: Boolean = false,
    val systemBrowsing: Boolean = false,
    val elevationMode: String = "off",
    val isLoading: Boolean = false,
    val isSelectionMode: Boolean = false,
    val searchDeep: Boolean = false,
    val searchScanned: Int = 0,
    val searchCapped: Boolean = false,
    val accessIssue: DirectoryAccessIssue? = null
)

class BrowserViewModel(
    private val repo: FileSystemRepository = FileSystemRepository()
) : ViewModel() {

    companion object {
        private const val WATCH_DEBOUNCE_MILLIS = 500L
        private const val WATCH_MAX_WAIT_MILLIS = 1800L
        private const val MAX_FOLDER_SIZE_ENTRIES = 50_000
        private const val MAX_UNDO_STAGE_COPY_BYTES = 128L * 1024L * 1024L
        private const val MIN_CACHE_FREE_HEADROOM_BYTES = 64L * 1024L * 1024L
    }

    val repository: FileSystemRepository get() = repo

    private val rootDir: File = Environment.getExternalStorageDirectory()

    private val _state = MutableStateFlow(BrowserUiState(currentDir = rootDir))
    val state: StateFlow<BrowserUiState> = _state

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing

    private val _folderSize = MutableStateFlow(FolderSizeState())
    val folderSize: StateFlow<FolderSizeState> = _folderSize

    private var folderSizeJob: Job? = null
    private var folderSizeRefreshNonce: Long = 0L
    private val folderSizeCache = LinkedHashMap<Pair<String, Long>, Long>(16, 0.75f, true)

    private var cachedDirPath: String? = null
    private var cachedDirItems: List<FileItem>? = null

    private val _verifyActive = MutableStateFlow(false)
    val verifyActive: StateFlow<Boolean> = _verifyActive
    val tasks: StateFlow<List<ArchiveTask>> = TaskManager.tasks
    val activeTaskCount: StateFlow<Int> = TaskManager.activeCount
    val progressTaskId = MutableStateFlow<Long?>(null)

    private val _conflict = MutableStateFlow<ConflictRequest?>(null)
    val conflict: StateFlow<ConflictRequest?> = _conflict
    private var pendingPasteDone: ((Result<Unit>) -> Unit)? = null
    private var pendingExtractDone: ((Result<Unit>) -> Unit)? = null
    private var pendingExtractContext: Context? = null

    fun hideProgressDialog() {
        progressTaskId.value = null
    }

    fun showProgressDialog() {
        progressTaskId.value = tasks.value.firstOrNull { it.isActive }?.id
    }

    private val _preview = MutableStateFlow(ArchivePreviewUiState())
    val preview: StateFlow<ArchivePreviewUiState> = _preview

    private val _verify = MutableStateFlow(VerifyUiState())
    val verify: StateFlow<VerifyUiState> = _verify

    private var previewToken = 0
    private var lastShownOpRevision = 0L

    fun consumeUndoRedoPillRevision(revision: Long): Boolean {
        if (revision <= 0L || revision == lastShownOpRevision) return false
        lastShownOpRevision = revision
        return true
    }
    private var verifyToken = 0

    private var settingsRepo: SettingsRepository? = null
    private var favoritesJob: Job? = null
    private var settingsJob: Job? = null

    private val _defaultCompressFormat = MutableStateFlow(CompressFormat.ZIP)
    val defaultCompressFormat: StateFlow<CompressFormat> = _defaultCompressFormat

    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory: StateFlow<List<String>> = _searchHistory

    private var appSettings: AppSettings = AppSettings()

    fun defaultCompressionLevelFor(format: CompressFormat): Int = compressionLevelFor(format)

    private fun compressionLevelFor(format: CompressFormat): Int {
        if (CompressionLevels.spec(format) == null) return -1
        return CompressionLevels.clamp(format, appSettings.compressionLevel(format))
    }

    fun bindFavorites(repo: SettingsRepository) {
        settingsRepo = repo
        favoritesJob?.cancel()
        favoritesJob = viewModelScope.launch {
            repo.favorites.collect { favs ->
                _state.update { it.copy(favorites = favs) }
            }
        }
        settingsJob?.cancel()
        settingsJob = viewModelScope.launch {
            repo.settings.collect { value ->
                appSettings = value
                _defaultCompressFormat.value = value.defaultCompressFormatEnum()
                _searchHistory.value = value.searchHistory
            }
        }
    }

    suspend fun toggleFavorite(path: String): Boolean =
        settingsRepo?.toggleFavorite(path) ?: false

    suspend fun addFavorites(paths: Collection<String>): Int =
        settingsRepo?.addFavorites(paths) ?: 0

    suspend fun removeFavorites(paths: Collection<String>): Int =
        settingsRepo?.removeFavorites(paths) ?: 0

    suspend fun invertFavorites(paths: Collection<String>): Pair<Int, Int> =
        settingsRepo?.invertFavorites(paths) ?: (0 to 0)

    fun recordSearchHistory(query: String) {
        val repo = settingsRepo ?: return
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch { repo.addSearchHistory(trimmed) }
    }

    fun clearSearchHistory() {
        val repo = settingsRepo ?: return
        viewModelScope.launch { repo.clearSearchHistory() }
    }

    fun openPreview(file: File, password: String = "") {
        recordInteraction(file)
        val token = ++previewToken
        _preview.value = ArchivePreviewUiState(file = file, isLoading = true, passwordUsed = password)
        viewModelScope.launch {
            val result = repo.previewArchive(file, password.ifEmpty { null }, elevationEngine(), _state.value.elevationMode)
            if (token != previewToken) return@launch
            result.fold(
                onSuccess = { listing ->
                    _preview.value = ArchivePreviewUiState(file = file, listing = listing, passwordUsed = password)
                },
                onFailure = { e ->
                    _preview.value = ArchivePreviewUiState(file = file, error = previewArchiveError(e), passwordUsed = password)
                }
            )
        }
    }

    fun closePreview() {
        previewToken++
        _preview.value = ArchivePreviewUiState()
    }

    private var verifyJob: Job? = null
    @Volatile private var verifyTaskId: Long = 0L

    fun verifyArchive(file: File, password: String = "") {
        recordInteraction(file)
        val prevTaskId = verifyTaskId
        if (prevTaskId != 0L) {
            runCatching { RustBridge.cancelTask(prevTaskId) }
        }
        verifyJob?.cancel()
        val token = ++verifyToken
        val taskId = 0x4000_0000L + token
        verifyTaskId = taskId
        _verify.value = VerifyUiState(file = file, isLoading = true, passwordUsed = password)
        verifyJob = viewModelScope.launch {
            _verifyActive.value = true
            try {
                val result = repo.testArchive(
                    file,
                    password.ifEmpty { null },
                    elevationEngine(),
                    _state.value.elevationMode,
                    taskId = taskId
                )
                result.fold(
                    onSuccess = { report ->
                        if (token == verifyToken) {
                            _verify.value = VerifyUiState(file = file, report = report, passwordUsed = password)
                        }
                    },
                    onFailure = { e ->
                        if (token == verifyToken) {
                            _verify.value = VerifyUiState(file = file, error = verifyMessage(e), passwordUsed = password)
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (token == verifyToken) {
                    _verifyActive.value = false
                    verifyTaskId = 0L
                }
            }
        }
    }

    fun closeVerify() {
        verifyToken++
        val tid = verifyTaskId
        verifyTaskId = 0L
        if (tid != 0L) {
            runCatching { RustBridge.cancelTask(tid) }
        }
        verifyJob?.cancel()
        verifyJob = null
        _verify.value = VerifyUiState()
        _verifyActive.value = false
    }

    @StringRes
    private fun verifyMessage(e: Throwable): Int {
        val msg = e.message ?: ""
        return when {
            msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
            msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
            msg.contains("cancel", ignoreCase = true) -> R.string.browser_cancelled
            else -> R.string.browser_verification_failed
        }
    }

    @StringRes
    fun archiveOpMessage(e: Throwable?, @StringRes successText: Int, @StringRes failureText: Int): Int {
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

    fun cancelArchiveOp() {
        val tid = verifyTaskId
        if (tid != 0L) {
            runCatching { RustBridge.cancelTask(tid) }
        }
        verifyJob?.cancel()
        if (_verify.value.isLoading) {
            verifyToken++
            verifyTaskId = 0L
            _verify.value = VerifyUiState()
            _verifyActive.value = false
        }
        try {
            RustBridge.cancel()
        } catch (_: Throwable) {
        }
    }

    fun cancelArchiveOp(context: Context) {
        progressTaskId.value?.let { TaskManager.cancel(it) }
    }

    private fun observeTask(taskId: Long, onDone: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            val task = TaskManager.await(taskId)
            invalidateFolderSize(recompute = true)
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

    var clipboard by mutableStateOf<Pair<List<File>, Boolean>?>(null)
        private set

    private var initialized = false
    private var loadToken = 0
    private var searchJob: Job? = null
    private var searchDebounce: Job? = null
    private val opHistory = FileOpHistory(onEvict = { op ->
        if (op is ReversibleFileOp.StageDelete) {
            purgeStagedDelete(op.items)
        }
    })
    private var searchSettings = SearchSettings()

    fun setSearchSettings(settings: SearchSettings) {
        if (searchSettings == settings) return
        searchSettings = settings
        if (_state.value.query.isNotBlank()) refresh()
    }

    val volumes = MutableStateFlow<List<AppVolume>>(emptyList())

    private var volumeMonitor: VolumeMonitor? = null
    private var appCtx: Context? = null
    private var safHelper: SafGrants? = null
    private var historyRepo: HistoryRepository? = null
    private var trashRepo: TrashRepository? = null
    private var historyEnabled = true
    private var autoRefreshEnabled = false
    private var watcher: DirectoryWatcher? = null
    private var watchDebounce: Job? = null
    private var watchBurstStartedAt = 0L

    private val _recents = MutableStateFlow<List<FileItem>>(emptyList())
    val recents: StateFlow<List<FileItem>> = _recents

    private val _recentsScanning = MutableStateFlow(false)
    val recentsScanning: StateFlow<Boolean> = _recentsScanning

    private val _recentsScanned = MutableStateFlow(0)
    val recentsScanned: StateFlow<Int> = _recentsScanned

    private val _recentsCapped = MutableStateFlow(false)
    val recentsCapped: StateFlow<Boolean> = _recentsCapped

    private var recentsJob: Job? = null
    private var recentsLoaded = false

    private val _safGrants = MutableStateFlow<Map<String, Uri>>(emptyMap())
    val safGrants: StateFlow<Map<String, Uri>> = _safGrants

    private val _forcedSaf = MutableStateFlow<Set<String>>(emptySet())
    val forcedSaf: StateFlow<Set<String>> = _forcedSaf

    private val _safAutoFallback = MutableStateFlow(true)
    val safAutoFallback: StateFlow<Boolean> = _safAutoFallback

    val grantRequest = MutableStateFlow<AppVolume?>(null)

    fun initialize(
        initialPath: String?,
        hideHidden: Boolean,
        sortBy: SortBy = SortBy.NAME,
        ascending: Boolean = true,
        viewMode: ViewMode = ViewMode.LIST,
        foldersFirst: Boolean = true,
        elevationMode: String = "off",
        appContext: Context,
        safAutoFallback: Boolean = true,
        systemBrowsing: Boolean = false,
        typeFilter: TypeFilter = TypeFilter.ALL
    ) {
        if (initialized) return
        initialized = true
        val ctx = appContext.applicationContext ?: appContext
        appCtx = ctx
        historyRepo = HistoryRepository.get(ctx)
        trashRepo = TrashRepository.get(ctx)
        if (repo.tempDir == null) {
            runCatching { repo.tempDir = ctx.cacheDir }
        }
        val dir = initialPath?.let { File(it) }?.takeIf { it.isDirectory } ?: rootDir
        _state.value = _state.value.copy(
            currentDir = dir,
            hideHidden = hideHidden,
            sortBy = sortBy,
            ascending = ascending,
            typeFilter = typeFilter,
            viewMode = viewMode,
            foldersFirst = foldersFirst,
            elevationMode = elevationMode,
            systemBrowsing = systemBrowsing
        )
        volumeMonitor?.stop()
        volumeMonitor = VolumeMonitor(ctx) { newVolumes ->
            volumes.value = newVolumes
            repo.safVolumes = newVolumes
            try {
                val current = _state.value.currentDir
                if (!current.exists()) {
                    navigateTo(deepestVolumeFor(current, newVolumes)?.root ?: rootDir)
                }
            } catch (_: Exception) {
            }
        }
        volumeMonitor?.start()
        val grants = SafGrants(ctx)
        safHelper = grants
        repo.safBridge = SafBridge(ctx, grants)
        repo.safAutoFallback = safAutoFallback
        _safAutoFallback.value = safAutoFallback
        viewModelScope.launch {
            grants.grants.collect { _safGrants.value = it }
        }
        viewModelScope.launch {
            grants.forcedSaf.collect {
                _forcedSaf.value = it
                repo.safPreferredVolumes = it
            }
        }
        refresh()
        ensureFolderSize(dir)
    }

    fun ensureFolderSize(dir: File = _state.value.currentDir, forceRecompute: Boolean = false) {
        val path = dir.absolutePath
        val nonce: Long
        val cacheKey: Pair<String, Long>
        val cached: Long?
        synchronized(folderSizeCache) {
            if (forceRecompute) {
                folderSizeRefreshNonce++
                folderSizeCache.clear()
            }
            nonce = folderSizeRefreshNonce
            cacheKey = path to nonce
            cached = folderSizeCache[cacheKey]
        }
        if (cached != null) {
            folderSizeJob?.cancel()
            folderSizeJob = null
            _folderSize.value = FolderSizeState(path = path, bytes = cached, isCalculating = false)
            return
        }
        if (!forceRecompute && folderSizeJob?.isActive == true && _folderSize.value.path == path) {
            return
        }
        folderSizeJob?.cancel()
        _folderSize.value = FolderSizeState(path = path, bytes = null, isCalculating = true)
        folderSizeJob = viewModelScope.launch(Dispatchers.IO) {
            val totalBytes = calculateRecursiveFolderSize(dir)
            if (nonce == folderSizeRefreshNonce && _state.value.currentDir.absolutePath == path) {
                if (totalBytes != null) {
                    synchronized(folderSizeCache) {
                        folderSizeCache[cacheKey] = totalBytes
                        if (folderSizeCache.size > 32) {
                            val eldest = folderSizeCache.entries.firstOrNull()?.key
                            if (eldest != null) folderSizeCache.remove(eldest)
                        }
                    }
                }
                _folderSize.value = FolderSizeState(path = path, bytes = totalBytes, isCalculating = false)
            }
        }
    }

    private fun invalidateFolderSize(recompute: Boolean = true) {
        folderSizeRefreshNonce++
        synchronized(folderSizeCache) {
            folderSizeCache.clear()
        }
        folderSizeJob?.cancel()
        folderSizeJob = null
        val dir = _state.value.currentDir
        if (recompute) {
            ensureFolderSize(dir, forceRecompute = false)
        } else {
            _folderSize.value = FolderSizeState(path = dir.absolutePath, bytes = null, isCalculating = false)
        }
    }

    private suspend fun calculateRecursiveFolderSize(root: File): Long? {
        val elevated = elevationEngine()?.takeIf { repo.canUseElevatedForPath(root.absolutePath, write = false) }
        val rootDirect = runCatching { root.listFiles() }.getOrNull()
        val rootBlockedByScoped = rootDirect != null &&
            rootDirect.isEmpty() &&
            com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath(root.absolutePath) &&
            !com.kerneldroid.karchiver.data.isOwnAppExternalDataPath(root.absolutePath)
        if (rootDirect == null || rootBlockedByScoped) {
            if (elevated == null) return null
            var total = 0L
            var visited = 0
            val stack = ArrayDeque<File>()
            stack.addLast(root)
            var readRoot = false
            while (stack.isNotEmpty()) {
                coroutineContext.ensureActive()
                val current = stack.removeLast()
                val entries = runCatching { elevated.listDetailed(current) }.getOrNull()
                if (entries == null) {
                    if (!readRoot) return null
                    continue
                }
                readRoot = true
                for (entry in entries) {
                    coroutineContext.ensureActive()
                    if (++visited > MAX_FOLDER_SIZE_ENTRIES) return null
                    if (entry.isDirectory) {
                        stack.addLast(entry.file)
                    } else {
                        total += entry.size.coerceAtLeast(0L)
                    }
                }
            }
            return total
        }

        var total = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            coroutineContext.ensureActive()
            val current = stack.removeLast()
            val children = if (current == root) rootDirect else runCatching { current.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                coroutineContext.ensureActive()
                if (++visited > MAX_FOLDER_SIZE_ENTRIES) return null
                val isSymlink = runCatching {
                    java.nio.file.Files.isSymbolicLink(child.toPath())
                }.getOrDefault(false)
                if (isSymlink) continue
                if (runCatching { child.isDirectory }.getOrDefault(false)) {
                    stack.addLast(child)
                } else {
                    total += runCatching { child.length() }.getOrDefault(0L)
                }
            }
        }
        return total
    }

    fun refreshVolumes() {
        val ctx = appCtx ?: return
        viewModelScope.launch {
            volumes.value = loadAppVolumes(ctx)
            repo.safVolumes = volumes.value
        }
    }

    fun loadRecents(force: Boolean = false) {
        if (recentsLoaded && !force && _recents.value.isNotEmpty()) return
        val ctx = appCtx ?: return
        recentsJob?.cancel()
        recentsJob = viewModelScope.launch {
            val roots = volumes.value
                .ifEmpty { runCatching { loadAppVolumes(ctx) }.getOrDefault(emptyList()) }
                .map { it.root }
                .ifEmpty { listOf(rootDir) }
            _recentsScanning.value = true
            _recentsScanned.value = 0
            _recentsCapped.value = false
            try {
                val result = withContext(Dispatchers.IO) {
                    scanRecents(
                        roots = roots,
                        listDir = { dir ->
                            repo.listDir(
                                dir,
                                SortBy.DATE,
                                ascending = false,
                                foldersFirst = false,
                                elevated = elevationEngine()
                            )
                        },
                        onProgress = { _recentsScanned.value = it },
                        onBatch = { items -> _recents.value = items }
                    )
                }
                _recents.value = result.items
                _recentsCapped.value = result.capped
                recentsLoaded = true
            } finally {
                _recentsScanning.value = false
            }
        }
    }

    fun refreshRecents() = loadRecents(force = true)

    fun currentVolumeRoot(): File {
        return deepestVolumeFor(_state.value.currentDir, volumes.value)?.root ?: rootDir
    }

    fun switchVolume(v: AppVolume) {
        navigateTo(v.root)
    }

    fun forgetGrant(volumeId: String) {
        viewModelScope.launch {
            safHelper?.forget(volumeId)
        }
    }

    fun setForceSaf(volumeId: String, force: Boolean) {
        viewModelScope.launch {
            safHelper?.setForcedSaf(volumeId, force)
        }
    }

    fun syncSafPrefs(value: Boolean) {
        _safAutoFallback.value = value
        repo.safAutoFallback = value
    }

    suspend fun onTreeGranted(uri: Uri, volumeId: String) {
        safHelper?.takeGrant(volumeId, uri)
        if (grantRequest.value?.id == volumeId) grantRequest.value = null
        refreshVolumes()
    }

    fun dismissGrantRequest() {
        grantRequest.value = null
    }

    private fun maybeRequestGrant(result: Result<Unit>) {
        if (result.isSuccess) return
        val msg = result.exceptionOrNull()?.message.orEmpty()
        val denied = msg.contains("denied", ignoreCase = true) ||
            msg.contains("permission", ignoreCase = true) ||
            msg.contains("EACCES", ignoreCase = true) ||
            msg.contains("not allowed", ignoreCase = true) ||
            msg.contains("could not create", ignoreCase = true) ||
            msg.contains("failed", ignoreCase = true)
        if (!denied) return
        val volume = deepestVolumeFor(_state.value.currentDir, volumes.value)
            ?.takeIf { it.isRemovable }
            ?: return
        if (_safGrants.value.containsKey(volume.id)) return
        grantRequest.value = volume
    }

    fun setElevationMode(value: String) {
        if (_state.value.elevationMode == value) return
        _state.value = _state.value.copy(elevationMode = value)
        refresh()
    }

    fun setTempDir(dir: File) {
        repo.tempDir = dir
    }

    private fun elevationEngine(): ElevatedFS? = elevationEngineFor(_state.value.elevationMode)


    fun applyExplorerPrefs(sortBy: SortBy, ascending: Boolean, viewMode: ViewMode, foldersFirst: Boolean) {
        val s = _state.value
        if (s.sortBy == sortBy && s.ascending == ascending && s.viewMode == viewMode && s.foldersFirst == foldersFirst) return
        _state.value = s.copy(sortBy = sortBy, ascending = ascending, viewMode = viewMode, foldersFirst = foldersFirst)
        refresh()
    }

    fun setHideHidden(value: Boolean) {
        if (_state.value.hideHidden == value) return
        _state.value = _state.value.copy(hideHidden = value)
        refresh()
    }

    fun setAutoRefresh(value: Boolean) {
        autoRefreshEnabled = value
        if (!value) stopWatching()
    }

    fun startWatching() {
        if (!autoRefreshEnabled) return
        val dir = _state.value.currentDir
        val path = dir.absolutePath
        if (watcher?.directory == path) return
        stopWatching()
        val created = DirectoryWatcher { onWatchedDirectoryChanged() }
        if (created.watch(dir)) watcher = created
    }

    fun stopWatching() {
        watchDebounce?.cancel()
        watchDebounce = null
        watchBurstStartedAt = 0L
        watcher?.stop()
        watcher = null
    }

    private fun onWatchedDirectoryChanged() {
        viewModelScope.launch {
            val now = SystemClock.uptimeMillis()
            if (watchBurstStartedAt == 0L) watchBurstStartedAt = now
            watchDebounce?.cancel()
            if (now - watchBurstStartedAt >= WATCH_MAX_WAIT_MILLIS) {
                watchBurstStartedAt = 0L
                silentRefresh()
            } else {
                watchDebounce = launch {
                    delay(WATCH_DEBOUNCE_MILLIS)
                    watchBurstStartedAt = 0L
                    silentRefresh()
                }
            }
        }
    }

    private fun silentRefresh() {
        val s = _state.value
        if (_refreshing.value || s.isLoading) return
        if (s.searchDeep && s.query.isNotBlank()) return
        val dir = s.currentDir
        if (!dir.exists()) {
            var ancestor = dir.parentFile
            while (ancestor != null && !ancestor.exists()) ancestor = ancestor.parentFile
            if (ancestor != null && ancestor.isDirectory) navigateTo(ancestor) else refresh()
            return
        }
        invalidateFolderSize(recompute = true)
        refresh(silent = true)
    }

    fun refresh(silent: Boolean = false, pullToRefresh: Boolean = false) {
        val s = _state.value
        val token = ++loadToken
        searchJob?.cancel()
        searchJob = null
        val options = searchOptions(s)
        val parsed = parseSearchQuery(s.query)
        val search = if (!options.searchInArchives && parsed.archiveParts.isNotEmpty()) {
            parsed.copy(nameParts = parsed.nameParts + parsed.archiveParts, archiveParts = emptyList())
        } else {
            parsed
        }
        val deep = search.requiresDeepSearch(options)
        _state.value = s.copy(
            isLoading = if (silent) s.isLoading else true,
            searchDeep = deep,
            searchScanned = 0,
            searchCapped = false
        )
        if (pullToRefresh) {
            _refreshing.value = true
            ensureFolderSize(s.currentDir, forceRecompute = true)
        }
        fun selectionFor(list: List<FileItem>): Set<String> = when {
            silent -> s.selected.filter { path -> list.any { it.file.absolutePath == path } }.toSet()
            s.isSelectionMode -> s.selected
            else -> emptySet()
        }
        val job = viewModelScope.launch {
            try {
                if (deep) {
                    val result = withContext(Dispatchers.IO) {
                        DeepSearch(repo).run(s.currentDir, search, options, elevationEngine()) { scanned ->
                            if (token == loadToken) _state.update { it.copy(searchScanned = scanned) }
                        }
                    }
                    if (token != loadToken) return@launch
                    val filteredDeep = result.items.filter { matchesTypeFilter(it, s.typeFilter) }
                    val selected = selectionFor(filteredDeep)
                    _state.update {
                        it.copy(
                            items = filteredDeep,
                            isLoading = false,
                            searchDeep = true,
                            searchScanned = result.scanned,
                            searchCapped = result.capped,
                            selected = selected,
                            isSelectionMode = if (silent) selected.isNotEmpty() else s.isSelectionMode,
                            accessIssue = null
                        )
                    }
                } else {
                    val elevated = elevationEngine()
                    val isRestrictedAndroid = isAndroidDataOrObbPath(s.currentDir.absolutePath) &&
                        !isOwnAppExternalDataPath(s.currentDir.absolutePath)
                    val listing = repo.listDirWithStatus(
                        s.currentDir,
                        s.sortBy,
                        s.ascending,
                        s.foldersFirst,
                        elevated,
                        elevatedFirst = elevated != null && ((canBrowseSystem() && isSystemPath(s.currentDir)) || isRestrictedAndroid),
                        elevationMode = s.elevationMode
                    )
                    val items = listing.items
                        .asSequence()
                        .filter { !s.hideHidden || !it.name.startsWith(".") }
                        .filter { matchesTypeFilter(it, s.typeFilter) }
                        .filter { search.isEmpty || it.matchesSearch(search) }
                        .toList()
                    if (token != loadToken) return@launch
                    if (search.isEmpty) {
                        cachedDirPath = s.currentDir.absolutePath
                        cachedDirItems = items
                    }
                    val selected = selectionFor(items)
                    _state.update {
                        it.copy(
                            items = items,
                            isLoading = false,
                            searchDeep = false,
                            searchScanned = 0,
                            searchCapped = false,
                            selected = selected,
                            isSelectionMode = if (silent) selected.isNotEmpty() else s.isSelectionMode,
                            accessIssue = if (items.isEmpty()) listing.accessIssue else null
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (token == loadToken) {
                    _state.update { it.copy(isLoading = false) }
                }
            } finally {
                if (token == loadToken && pullToRefresh) _refreshing.value = false
            }
        }
        searchJob = job
    }

    private fun matchesTypeFilter(item: FileItem, filter: TypeFilter): Boolean = when (filter) {
        TypeFilter.ALL -> true
        TypeFilter.FOLDERS -> item.isDirectory
        TypeFilter.FILES -> !item.isDirectory
    }

    private fun searchOptions(s: BrowserUiState): SearchOptions = SearchOptions(
        searchInContent = searchSettings.searchInContent,
        searchInArchives = searchSettings.searchInArchives,
        caseSensitive = searchSettings.caseSensitive,
        maxScanBytes = searchSettings.maxScanMb.toLong() * 1024L * 1024L,
        hideHidden = s.hideHidden,
        elevationMode = s.elevationMode
    )

    fun canBrowseSystem(): Boolean =
        _state.value.systemBrowsing && _state.value.elevationMode != "off"

    fun isSystemPath(dir: File): Boolean = deepestVolumeFor(dir, volumes.value) == null

    fun canGoUp(): Boolean {
        val current = _state.value.currentDir
        if (canBrowseSystem()) return current.parentFile != null
        if (current.absolutePath == currentVolumeRoot().absolutePath) return false
        return current.parentFile != null
    }

    fun showsUpArrow(): Boolean = canBrowseSystem() && canGoUp() && isSystemPath(_state.value.currentDir)

    fun setSystemBrowsing(value: Boolean) {
        if (_state.value.systemBrowsing == value) return
        _state.value = _state.value.copy(systemBrowsing = value)
        refresh()
    }

    fun recordInteraction(file: File) {
        if (!historyEnabled) return
        val repo = historyRepo ?: return
        viewModelScope.launch { repo.record(file) }
    }

    fun setHistoryEnabled(value: Boolean) {
        historyEnabled = value
    }

    fun setTrashEnabled(value: Boolean) {
        if (_state.value.trashEnabled == value) return
        _state.value = _state.value.copy(trashEnabled = value)
    }

    fun navigateTo(dir: File) {
        val allowed = dir.isDirectory || (canBrowseSystem() && dir.isAbsolute)
        if (!allowed) return
        cachedDirPath = null
        cachedDirItems = null
        folderSizeJob?.cancel()
        folderSizeJob = null
        _state.update {
            it.copy(
                currentDir = dir,
                selected = emptySet(),
                isSelectionMode = false,
                query = ""
            )
        }
        recordInteraction(dir)
        refresh()
        ensureFolderSize(dir)
    }

    fun navigateUp(): Boolean {
        val parent = _state.value.currentDir.parentFile ?: return false
        if (!canGoUp()) return false
        navigateTo(parent)
        return true
    }

    fun toggleSelect(path: String) {
        _state.update { s ->
            val newSel = if (s.selected.contains(path)) s.selected - path else s.selected + path
            s.copy(selected = newSel, isSelectionMode = newSel.isNotEmpty())
        }
    }

    fun setSelection(paths: Set<String>) {
        _state.update { s ->
            if (s.selected == paths) s
            else s.copy(selected = paths, isSelectionMode = paths.isNotEmpty())
        }
    }

    fun selectAll() {
        val s = _state.value
        val all = s.items.map { it.file.absolutePath }.toSet()
        if (all.isEmpty()) return
        if (s.selected.containsAll(all)) {
            clearSelection()
            return
        }
        _state.value = s.copy(selected = all, isSelectionMode = true)
    }

    fun invertSelection() {
        _state.update { s ->
            val all = s.items.map { it.file.absolutePath }.toSet()
            val inverted = all - s.selected
            s.copy(selected = inverted, isSelectionMode = inverted.isNotEmpty())
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selected = emptySet(), isSelectionMode = false) }
    }

    fun setSort(sort: SortBy) {
        val s = _state.value
        val asc = if (s.sortBy == sort) !s.ascending else true
        _state.value = s.copy(sortBy = sort, ascending = asc)
        persistExplorerPrefs(sort = sort, ascending = asc)
        refresh()
    }

    fun setAscending(ascending: Boolean) {
        if (_state.value.ascending == ascending) return
        _state.value = _state.value.copy(ascending = ascending)
        persistExplorerPrefs(ascending = ascending)
        refresh()
    }

    fun setViewMode(mode: ViewMode) {
        if (_state.value.viewMode == mode) return
        _state.value = _state.value.copy(viewMode = mode)
        persistExplorerPrefs(viewMode = mode)
    }

    fun setTypeFilter(filter: TypeFilter) {
        if (_state.value.typeFilter == filter) return
        _state.value = _state.value.copy(typeFilter = filter)
        val repo = settingsRepo
        if (repo != null) {
            viewModelScope.launch { repo.setDefaultTypeFilter(filter) }
        }
        refresh()
    }

    private fun persistExplorerPrefs(
        sort: SortBy? = null,
        ascending: Boolean? = null,
        viewMode: ViewMode? = null
    ) {
        val repo = settingsRepo ?: return
        viewModelScope.launch {
            sort?.let { repo.setDefaultSort(it) }
            ascending?.let { repo.setDefaultAscending(it) }
            viewMode?.let { repo.setDefaultView(if (it == ViewMode.GRID) "grid" else "list") }
        }
    }

    fun setQuery(q: String) {
        val prev = _state.value.query
        if (prev == q) return
        searchDebounce?.cancel()
        if (q.isEmpty()) {
            searchJob?.cancel()
            searchJob = null
            val currentPath = _state.value.currentDir.absolutePath
            val cached = if (cachedDirPath == currentPath) cachedDirItems else null
            _state.update { s ->
                s.copy(
                    query = "",
                    items = cached ?: s.items,
                    isLoading = false,
                    searchDeep = false,
                    searchScanned = 0,
                    searchCapped = false
                )
            }
            refresh(silent = true)
            return
        }
        _state.update { it.copy(query = q) }
        searchDebounce = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MILLIS)
            val s = _state.value
            val options = searchOptions(s)
            val parsed = parseSearchQuery(s.query)
            val search = if (!options.searchInArchives && parsed.archiveParts.isNotEmpty()) {
                parsed.copy(nameParts = parsed.nameParts + parsed.archiveParts, archiveParts = emptyList())
            } else {
                parsed
            }
            val willBeDeep = search.requiresDeepSearch(options)
            refresh(silent = !willBeDeep, pullToRefresh = false)
        }
    }

    fun copySelection() {
        val files = selectedFiles(); if (files.isEmpty()) return
        clipboard = files to false
        clearSelection()
    }

    fun cutSelection() {
        val files = selectedFiles(); if (files.isEmpty()) return
        clipboard = files to true
        clearSelection()
    }

    fun cancelClipboard() { clipboard = null }

    fun paste(onDone: (Result<Unit>) -> Unit = {}) {
        val (files, isCut) = clipboard ?: return
        viewModelScope.launch {
            val dest = _state.value.currentDir
            val existing = repo.listNames(dest, elevationEngine())
            val conflicts = conflictsAmong(existing, files.map { it.name })
            if (conflicts.isNotEmpty()) {
                pendingPasteDone = onDone
                _conflict.value = ConflictRequest.Paste(
                    files = files,
                    move = isCut,
                    destDir = dest,
                    existingNames = existing,
                    names = conflicts
                )
                return@launch
            }
            performPaste(files, dest, isCut, existing, ConflictPolicy.REPLACE, onDone)
        }
    }

    private fun performPaste(
        files: List<File>,
        destDir: File,
        move: Boolean,
        existingNames: Set<String>,
        policy: ConflictPolicy,
        onDone: (Result<Unit>) -> Unit
    ) {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true) }
            val elevated = elevationEngine()
            val plan = buildCopyPlan(files, existingNames, policy)
            val r = if (move) {
                repo.cut(files, destDir, policy, existingNames, elevated)
            } else {
                repo.copy(files, destDir, policy, existingNames, elevated)
            }
            if (r.isSuccess && plan.isNotEmpty()) {
                val pairs = plan.mapNotNull { item ->
                    val dst = File(destDir, item.destName)
                    val sameFile = runCatching { item.source.canonicalPath == dst.canonicalPath }
                        .getOrElse { item.source.absolutePath == dst.absolutePath }
                    if (sameFile) return@mapNotNull null
                    if (!move && existingNames.contains(item.destName)) return@mapNotNull null
                    item.source to dst
                }
                if (pairs.isNotEmpty()) {
                    recordOp(if (move) ReversibleFileOp.Move(pairs) else ReversibleFileOp.Copy(pairs))
                }
            }
            clipboard = null
            invalidateFolderSize(recompute = true)
            refresh()
            maybeRequestGrant(r)
            onDone(r)
        }
    }

    fun resolveConflict(policy: ConflictPolicy) {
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
                    done
                )
            }
            is ConflictRequest.Extract -> {
                val context = pendingExtractContext
                val done = pendingExtractDone ?: {}
                pendingExtractContext = null
                pendingExtractDone = null
                if (context == null) {
                    done(Result.failure(Exception("Extraction context lost")))
                    return
                }
                when (policy) {
                    ConflictPolicy.REPLACE -> performExtract(
                        context, request.archive, request.destDir, request.password, null, done, request.relaxLimits
                    )
                    ConflictPolicy.SKIP -> {
                        val only = request.topLevel.filterNot { request.existingNames.contains(it) }
                        if (only.isEmpty()) {
                            done(Result.failure(Exception("Nothing to extract")))
                            return
                        }
                        performExtract(
                            context, request.archive, request.destDir, request.password, only, done, request.relaxLimits
                        )
                    }
                    ConflictPolicy.KEEP_BOTH -> {
                        val parent = request.destDir.parentFile ?: request.destDir
                        viewModelScope.launch {
                            val taken = repo.listNames(parent, elevationEngine())
                            val renamed = uniqueName(request.destDir.name, taken)
                            performExtract(
                                context, request.archive, File(parent, renamed), request.password, null, done, request.relaxLimits
                            )
                        }
                    }
                }
            }
        }
    }

    fun dismissConflict() {
        _conflict.value = null
        pendingPasteDone = null
        pendingExtractDone = null
        pendingExtractContext = null
    }

    private suspend fun stageForUndoDelete(files: List<File>): List<StagedDeleteItem>? = withContext(Dispatchers.IO) {
        val ctx = appCtx ?: return@withContext null
        val root = File(ctx.cacheDir, "undo-delete").apply { mkdirs() }
        val staged = ArrayList<StagedDeleteItem>(files.size)
        for (file in files) {
            if (!file.exists()) return@withContext null
            val batchDir = File(root, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
            val dst = File(batchDir, file.name)
            val moved = file.renameTo(dst) || run {
                val neededBytes = estimateSizeCapped(file, MAX_UNDO_STAGE_COPY_BYTES) ?: return@run false
                val availBytes = runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0L)
                if (neededBytes > MAX_UNDO_STAGE_COPY_BYTES || availBytes < neededBytes + MIN_CACHE_FREE_HEADROOM_BYTES) {
                    return@run false
                }
                runCatching {
                    if (file.isDirectory) {
                        file.copyRecursively(dst, overwrite = true) && file.deleteRecursively()
                    } else {
                        file.copyTo(dst, overwrite = true)
                        file.delete()
                    }
                }.getOrDefault(false)
            }
            if (!moved) {
                for (prev in staged) {
                    runCatching { File(prev.stagedPath).renameTo(File(prev.originalPath)) }
                }
                runCatching { batchDir.deleteRecursively() }
                return@withContext null
            }
            staged.add(StagedDeleteItem(file.absolutePath, dst.absolutePath))
        }
        staged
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
        viewModelScope.launch(Dispatchers.IO) {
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

    fun deleteSelection(onDone: (Result<Unit>) -> Unit = {}) {
        val files = selectedFiles(); if (files.isEmpty()) return
        viewModelScope.launch {
            val trash = trashRepo
            val elevated = elevationEngine()
            val r = if (_state.value.trashEnabled && trash != null) {
                val report = trash.trash(files, elevated)
                if (report.trashed.isNotEmpty()) {
                    recordOp(ReversibleFileOp.TrashDelete(report.trashed))
                }
                if (report.isComplete) {
                    Result.success(Unit)
                } else {
                    Result.failure(Exception(appCtx?.getString(R.string.browser_could_not_move_to_trash_list, report.failed.joinToString(", "))))
                }
            } else {
                val staged = if (elevated == null) stageForUndoDelete(files) else null
                if (staged != null && staged.isNotEmpty()) {
                    recordOp(ReversibleFileOp.StageDelete(staged))
                    Result.success(Unit)
                } else {
                    repo.delete(files, elevated)
                }
            }
            clearSelection(); invalidateFolderSize(recompute = true); refresh(); maybeRequestGrant(r); onDone(r)
        }
    }

    fun deleteFile(file: File, onDone: (Result<Unit>) -> Unit = {}) {
        viewModelScope.launch {
            val trash = trashRepo
            val elevated = elevationEngine()
            val r = if (_state.value.trashEnabled && trash != null) {
                val report = trash.trash(listOf(file), elevated)
                if (report.trashed.isNotEmpty()) {
                    recordOp(ReversibleFileOp.TrashDelete(report.trashed))
                }
                if (report.isComplete) Result.success(Unit)
                else Result.failure(Exception("Could not move to Trash"))
            } else {
                val staged = if (elevated == null) stageForUndoDelete(listOf(file)) else null
                if (staged != null && staged.isNotEmpty()) {
                    recordOp(ReversibleFileOp.StageDelete(staged))
                    Result.success(Unit)
                } else {
                    repo.delete(listOf(file), elevated)
                }
            }
            invalidateFolderSize(recompute = true); refresh(); onDone(r)
        }
    }

    fun createFolder(name: String, onDone: (Result<Unit>) -> Unit = {}) {
        val trimmed = name.trim(); if (trimmed.isEmpty()) return
        val parent = _state.value.currentDir
        viewModelScope.launch {
            val r = repo.createDirectory(parent, trimmed, elevationEngine())
            if (r.isSuccess) recordOp(ReversibleFileOp.CreateFolder(File(parent, trimmed)))
            invalidateFolderSize(recompute = true); refresh(); maybeRequestGrant(r); onDone(r)
        }
    }

    fun createFile(name: String, onDone: (Result<Unit>) -> Unit = {}) {
        val trimmed = name.trim(); if (trimmed.isEmpty()) return
        val parent = _state.value.currentDir
        viewModelScope.launch {
            val r = repo.createFile(parent, trimmed, elevationEngine())
            if (r.isSuccess) recordOp(ReversibleFileOp.CreateFile(File(parent, trimmed)))
            invalidateFolderSize(recompute = true); refresh(); maybeRequestGrant(r); onDone(r)
        }
    }

    fun startCompress(
        context: Context,
        name: String = "archive.zip",
        format: CompressFormat = CompressFormat.ZIP,
        password: String = "",
        encryptHeader: Boolean = true,
        destDir: File = _state.value.currentDir,
        levelOverride: Int? = null,
        splitSizeBytes: Long = 0L,
        onDone: (Result<Unit>) -> Unit = {}
    ) {
        val files = selectedFiles(); if (files.isEmpty()) return
        val safeName = normalizeArchiveName(name, format)
        val dest = File(destDir, safeName)
        val effectiveLevel = levelOverride ?: compressionLevelFor(format)
        clearSelection()
        val taskId = TaskManager.startCompress(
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
        progressTaskId.value = taskId
        observeTask(taskId, onDone)
    }

    fun startExtract(
        context: Context,
        file: File,
        password: String = "",
        relaxLimits: Boolean = false,
        onDone: (Result<Unit>) -> Unit = {}
    ) {
        startExtractTo(context, file, File(file.parentFile, nameWithoutArchiveExtension(file.name)), password, relaxLimits, onDone)
    }

    fun startExtractTo(
        context: Context,
        file: File,
        destDir: File,
        password: String = "",
        relaxLimits: Boolean = false,
        onDone: (Result<Unit>) -> Unit = {}
    ) {
        if (!FormatRegistry.isArchiveFile(file.name)) {
            onDone(Result.failure(IllegalArgumentException("Not archive"))); return
        }
        viewModelScope.launch {
            val dest = destDir
            val existing = repo.listNames(dest, elevationEngine())
            val topLevel = if (existing.isEmpty()) {
                emptyList()
            } else {
                val listing = repo.previewArchive(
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

    private fun performExtract(
        context: Context,
        file: File,
        destDir: File,
        password: String,
        onlyNames: List<String>?,
        onDone: (Result<Unit>) -> Unit,
        relaxLimits: Boolean = false
    ) {
        val taskId = TaskManager.startExtract(context, file, destDir, password.ifEmpty { null }, _state.value.elevationMode, onlyNames, relaxLimits = relaxLimits)
        progressTaskId.value = taskId
        observeTask(taskId, onDone)
    }

    fun chmodFile(file: File, mode: Int, onDone: (Result<Unit>) -> Unit = {}) {
        viewModelScope.launch {
            val r = repo.chmod(file, mode, elevationEngine())
            refresh()
            onDone(r)
        }
    }

    fun renameFile(file: File, newName: String, onDone: (Result<File>) -> Unit = {}) {
        viewModelScope.launch {
            val r = repo.renameFile(file, newName, elevationEngine())
            r.getOrNull()?.let { renamed ->
                val parent = file.parentFile ?: renamed.parentFile
                if (parent != null && file.name != renamed.name) {
                    recordOp(ReversibleFileOp.Rename(parent, file.name, renamed.name))
                }
            }
            refresh()
            onDone(r)
        }
    }

    fun batchRename(items: List<BatchRenameItem>, onDone: (Result<Int>) -> Unit = {}) {
        val changed = items.filter { it.hasChanged && it.conflict == null }
        if (changed.isEmpty()) {
            onDone(Result.success(0))
            return
        }
        viewModelScope.launch {
            val elevated = elevationEngine()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val staged = ArrayList<Triple<File, File, String>>(changed.size)
                    // Phase 1: move each source to a unique temporary sibling to avoid collisions/swaps
                    for (entry in changed) {
                        val parent = entry.file.parentFile ?: error("Cannot rename root")
                        val tmpName = ".karchiver_batch_${java.util.UUID.randomUUID()}"
                        val tmpRes = repo.renameFile(entry.file, tmpName, elevated)
                        val tmpFile = tmpRes.getOrElse { err ->
                            // Roll back previously staged files
                            for ((orig, prevTmp, _) in staged.asReversed()) {
                                runCatching { repo.renameFile(prevTmp, orig.name, elevated) }
                            }
                            throw err
                        }
                        staged.add(Triple(entry.file, tmpFile, entry.newName.trim()))
                    }
                    // Phase 2: move each temp file to its final target name
                    val donePairs = ArrayList<Pair<File, File>>(staged.size)
                    for (idx in staged.indices) {
                        val (orig, tmpFile, targetName) = staged[idx]
                        val finalRes = repo.renameFile(tmpFile, targetName, elevated)
                        val finalFile = finalRes.getOrElse { err ->
                            // Roll back current and all remaining temp files to their original names
                            for (rem in idx until staged.size) {
                                val (remOrig, remTmp, _) = staged[rem]
                                runCatching { repo.renameFile(remTmp, remOrig.name, elevated) }
                            }
                            // Roll back already-renamed phase-2 files to their original names
                            for ((prevOrig, prevFinal) in donePairs.asReversed()) {
                                runCatching { repo.renameFile(prevFinal, prevOrig.name, elevated) }
                            }
                            throw err
                        }
                        donePairs.add(orig to finalFile)
                    }
                    donePairs
                }
            }
            result.getOrNull()?.takeIf { it.isNotEmpty() }?.let { pairs ->
                recordOp(ReversibleFileOp.Move(pairs))
            }
            clearSelection()
            invalidateFolderSize(recompute = true)
            refresh()
            onDone(result.map { it.size })
        }
    }

    private fun recordOp(op: ReversibleFileOp) {
        synchronized(opHistory) { opHistory.record(op) }
        syncUndoRedoState()
    }

    private fun syncUndoRedoState(bumpRevision: Boolean = true) {
        val (canU, canR) = synchronized(opHistory) { opHistory.canUndo to opHistory.canRedo }
        _state.update {
            it.copy(
                canUndo = canU,
                canRedo = canR,
                opRevision = if (bumpRevision) it.opRevision + 1L else it.opRevision
            )
        }
    }

    fun undo(onDone: (Result<Unit>) -> Unit = {}) {
        val op = synchronized(opHistory) { opHistory.popUndo() } ?: return
        syncUndoRedoState()
        viewModelScope.launch {
            val elevated = elevationEngine()
            val r: Result<Unit> = when (op) {
                is ReversibleFileOp.Rename -> {
                    val current = File(op.parent, op.newName)
                    repo.renameFile(current, op.oldName, elevated).map { }
                }
                is ReversibleFileOp.CreateFolder -> {
                    if (op.dir.isDirectory && op.dir.listFiles()?.isEmpty() != false) {
                        repo.delete(listOf(op.dir), elevated)
                    } else {
                        Result.failure(IllegalStateException("Folder is not empty"))
                    }
                }
                is ReversibleFileOp.CreateFile -> {
                    repo.delete(listOf(op.file), elevated)
                }
                is ReversibleFileOp.Move -> {
                    var failed: Throwable? = null
                    for ((origSrc, movedDst) in op.pairs.asReversed()) {
                        val origParent = origSrc.parentFile ?: continue
                        val res = if (origParent == movedDst.parentFile) {
                            repo.renameFile(movedDst, origSrc.name, elevated).map { }
                        } else {
                            repo.moveExact(movedDst, origSrc, elevated)
                        }
                        if (res.isFailure) failed = res.exceptionOrNull()
                    }
                    if (failed == null) Result.success(Unit) else Result.failure(failed)
                }
                is ReversibleFileOp.Copy -> {
                    val created = op.pairs.map { it.second }.filter { elevated != null || it.exists() }
                    if (created.isEmpty()) Result.success(Unit) else repo.delete(created, elevated)
                }
                is ReversibleFileOp.TrashDelete -> {
                    val trash = trashRepo
                    if (trash == null) {
                        Result.failure(IllegalStateException("Trash unavailable"))
                    } else {
                        var failed: Throwable? = null
                        for (entry in op.entries.asReversed()) {
                            val res = trash.restore(entry, elevated)
                            if (res.isFailure) failed = res.exceptionOrNull()
                        }
                        if (failed == null) Result.success(Unit) else Result.failure(failed)
                    }
                }
                is ReversibleFileOp.StageDelete -> {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            for (item in op.items.asReversed()) {
                                val src = File(item.stagedPath)
                                val dst = File(item.originalPath)
                                dst.parentFile?.mkdirs()
                                val restored = src.renameTo(dst) || run {
                                    if (src.isDirectory) {
                                        src.copyRecursively(dst, overwrite = true) && src.deleteRecursively()
                                    } else {
                                        src.copyTo(dst, overwrite = true)
                                        src.delete()
                                    }
                                }
                                if (!restored) error("Could not restore ${dst.name}")
                                src.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                            }
                        }
                    }
                }
            }
            synchronized(opHistory) {
                if (r.isSuccess) {
                    opHistory.pushRedo(op)
                } else {
                    opHistory.pushUndo(op)
                }
            }
            syncUndoRedoState()
            invalidateFolderSize(recompute = true)
            refresh()
            onDone(r)
        }
    }

    fun redo(onDone: (Result<Unit>) -> Unit = {}) {
        val op = synchronized(opHistory) { opHistory.popRedo() } ?: return
        syncUndoRedoState()
        viewModelScope.launch {
            val elevated = elevationEngine()
            val r: Result<Unit> = when (op) {
                is ReversibleFileOp.Rename -> {
                    val current = File(op.parent, op.oldName)
                    repo.renameFile(current, op.newName, elevated).map { }
                }
                is ReversibleFileOp.CreateFolder -> {
                    val parent = op.dir.parentFile ?: _state.value.currentDir
                    repo.createDirectory(parent, op.dir.name, elevated)
                }
                is ReversibleFileOp.CreateFile -> {
                    val parent = op.file.parentFile ?: _state.value.currentDir
                    repo.createFile(parent, op.file.name, elevated)
                }
                is ReversibleFileOp.Move -> {
                    var failed: Throwable? = null
                    for ((origSrc, movedDst) in op.pairs) {
                        val destParent = movedDst.parentFile ?: continue
                        val res = if (destParent == origSrc.parentFile) {
                            repo.renameFile(origSrc, movedDst.name, elevated).map { }
                        } else {
                            repo.moveExact(origSrc, movedDst, elevated)
                        }
                        if (res.isFailure) failed = res.exceptionOrNull()
                    }
                    if (failed == null) Result.success(Unit) else Result.failure(failed)
                }
                is ReversibleFileOp.Copy -> {
                    var failed: Throwable? = null
                    for ((origSrc, createdDst) in op.pairs) {
                        val res = repo.copyExact(origSrc, createdDst, elevated)
                        if (res.isFailure) failed = res.exceptionOrNull()
                    }
                    if (failed == null) Result.success(Unit) else Result.failure(failed)
                }
                is ReversibleFileOp.TrashDelete -> {
                    val trash = trashRepo
                    if (trash == null) {
                        Result.failure(IllegalStateException("Trash unavailable"))
                    } else {
                        val files = op.entries.map { File(it.originalPath) }.filter { it.exists() }
                        val report = trash.trash(files, elevated)
                        if (report.isComplete) {
                            synchronized(opHistory) { opHistory.pushUndo(ReversibleFileOp.TrashDelete(report.trashed)) }
                            syncUndoRedoState()
                            invalidateFolderSize(recompute = true)
                            refresh()
                            onDone(Result.success(Unit))
                            return@launch
                        } else {
                            Result.failure(Exception("Could not move to Trash"))
                        }
                    }
                }
                is ReversibleFileOp.StageDelete -> {
                    val files = op.items.map { File(it.originalPath) }.filter { it.exists() }
                    val restaged = stageForUndoDelete(files)
                    if (restaged != null && restaged.isNotEmpty()) {
                        synchronized(opHistory) { opHistory.pushUndo(ReversibleFileOp.StageDelete(restaged)) }
                        syncUndoRedoState()
                        invalidateFolderSize(recompute = true)
                        refresh()
                        onDone(Result.success(Unit))
                        return@launch
                    } else {
                        Result.failure(Exception("Could not redo delete"))
                    }
                }
            }
            synchronized(opHistory) {
                if (r.isSuccess) {
                    opHistory.pushUndo(op)
                } else {
                    opHistory.pushRedo(op)
                }
            }
            syncUndoRedoState()
            invalidateFolderSize(recompute = true)
            refresh()
            onDone(r)
        }
    }

    fun setFileModified(file: File, millis: Long, onDone: (Result<Unit>) -> Unit = {}) {
        viewModelScope.launch {
            val r = repo.setLastModified(file, millis, elevationEngine())
            if (r.isSuccess) {
                refresh()
            }
            onDone(r)
        }
    }

    suspend fun listSubfolders(dir: File): List<File> = withContext(Dispatchers.IO) {
        runCatching {
            val elevated = elevationEngine()
            val isRestrictedAndroid = isAndroidDataOrObbPath(dir.absolutePath) &&
                !isOwnAppExternalDataPath(dir.absolutePath)
            repo.listDir(
                dir,
                SortBy.NAME,
                ascending = true,
                foldersFirst = true,
                elevated = elevated,
                elevatedFirst = elevated != null && ((canBrowseSystem() && isSystemPath(dir)) || isRestrictedAndroid)
            )
                .filter { it.isDirectory && (!_state.value.hideHidden || !it.name.startsWith(".")) }
                .map { it.file }
        }.getOrDefault(emptyList())
    }

    fun selectedFiles(): List<File> {
        val sel = _state.value.selected
        return _state.value.items.filter { sel.contains(it.file.absolutePath) }.map { it.file }
    }

    fun openFile(context: Context, file: File) {
        if (file.isDirectory) { navigateTo(file); return }
        if (FormatRegistry.isArchiveFile(file.name)) return
        recordInteraction(file)
        if (file.canRead() && shareFile(context, file)) return
        viewModelScope.launch {
            val staged = repo.stageForOpen(file, elevationEngine()).getOrNull() ?: return@launch
            shareFile(context, staged)
        }
    }

    private fun shareFile(context: Context, file: File): Boolean {
        val ext = file.extension.lowercase()
        val mime = FormatRegistry.forExtension(ext).mime
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        } catch (_: Exception) { return false }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(intent, file.name))
            return true
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                context.startActivity(Intent.createChooser(fallback, file.name))
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    override fun onCleared() {
        synchronized(opHistory) { opHistory.clear() }
        super.onCleared()
        stopWatching()
        volumeMonitor?.stop()
        volumeMonitor = null
    }
}

@StringRes
internal fun previewArchiveError(e: Throwable): Int {
    val msg = e.message ?: ""
    return when {
        msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
        msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
        msg.contains("cancel", ignoreCase = true) -> R.string.browser_cancelled
        msg.contains("unsupported", ignoreCase = true) -> R.string.browser_preview_unsupported
        else -> R.string.browser_could_not_read_archive
    }
}
