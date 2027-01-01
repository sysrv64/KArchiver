package com.kerneldroid.karchiver.presentation.browser

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.BatchRenameItem
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.BrowserQuickFilter
import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.matchesQuickFilter
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.archive.ArchiveTask
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.compressionLevel
import com.kerneldroid.karchiver.data.defaultCompressFormatEnum
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.MAX_MEASUREMENT_CHILDREN
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import com.kerneldroid.karchiver.data.useSafFirst
import com.kerneldroid.karchiver.data.safItemsFor
import com.kerneldroid.karchiver.data.search.DeepSearch
import com.kerneldroid.karchiver.data.search.DeepSearchPhase
import com.kerneldroid.karchiver.data.search.SearchRoundGate
import com.kerneldroid.karchiver.data.search.DeepSearchResult
import com.kerneldroid.karchiver.data.search.SearchOptions
import com.kerneldroid.karchiver.data.search.listSearchScopedDirectory
import com.kerneldroid.karchiver.data.search.matchesSearch
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import com.kerneldroid.karchiver.data.search.requiresDeepSearch
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.trash.privateTrashRoot
import com.kerneldroid.karchiver.data.trash.TrashRepository
import com.kerneldroid.karchiver.data.watch.DirectoryWatcher
import com.kerneldroid.karchiver.presentation.storage.deepestVolumeFor
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val SEARCH_DEBOUNCE_MILLIS = 300L

class BrowserViewModel(
    private val repo: FileSystemRepository = FileSystemRepository()
) : ViewModel() {

    companion object {
        private const val WATCH_DEBOUNCE_MILLIS = 500L
        private const val WATCH_MAX_WAIT_MILLIS = 1800L
    }

    val repository: FileSystemRepository get() = repo

    private val rootDir: File = Environment.getExternalStorageDirectory()

    internal val _state = MutableStateFlow(BrowserUiState(currentDir = rootDir))
    val state: StateFlow<BrowserUiState> = _state

    private val _dualBrowser = MutableStateFlow(DualBrowserState())
    internal val dualBrowser: StateFlow<DualBrowserState> = _dualBrowser
    // Reject transitional combinations even if the collector observes the two
    // synchronous state writes in different emissions.
    internal fun browserRenderSnapshot() = BrowserRenderState(_state.value, _dualBrowser.value)
    internal val browserRenderState = combine(_state, _dualBrowser) { state, pair ->
        browserRenderStateOrNull(state, pair)
    }.filterNotNull()
    private var typeFilterDefault = TypeFilter.ALL
    private var inactiveJob: Job? = null
    private val paneNavigation = PaneNavigationOwner()
    private val paneNavigationJobs = mutableMapOf<BrowserPane, Job>()
    private var inactiveWatcher: DirectoryWatcher? = null
    private var inactiveDebounce: Job? = null
    private var inactiveRevision = 0L
    private var paneGeneration = 0L
    internal var clipboardVersion: Long = 0L
        private set
    internal var pastePreparing by mutableStateOf(false)
    internal var clipboardPasteVersion: Long? = null

    internal fun selectionProof(): PaneSelectionProof =
        PaneSelectionProof(paneGeneration, _state.value.currentDir, _state.value.selected)

    internal fun clearSelectionIfCurrent(proof: PaneSelectionProof) {
        if (selectionProof() == proof) clearSelection()
    }

    internal fun setDualModeEnabled(enabled: Boolean) {
        val pair = _dualBrowser.value
        if (enabled == (pair.inactive != null)) return
        inactiveJob?.cancel()
        cancelInactiveNavigation()
        inactiveRevision++
        if (!enabled) {
            _dualBrowser.value = pair.copy(inactive = null)
            stopInactiveWatcher()
            return
        }
        val current = _state.value
        // A new pane begins at the authorized current route, not a guessed disk.
        _dualBrowser.value = pair.copy(inactive = current.forInactiveDirectory(current.currentDir).copy(
            quickFilter = null, typeFilter = typeFilterDefault
        ))
        refreshInactivePane()
        syncInactiveWatcher()
    }

    internal fun isActiveBrowserPane(pane: BrowserPane, directory: File, epoch: Long): Boolean =
        _dualBrowser.value.active == pane && _dualBrowser.value.activeEpoch == epoch &&
            _state.value.paneEpoch == epoch && _state.value.currentDir == directory

    internal fun activateBrowserPane(pane: BrowserPane): Boolean {
        val paired = _dualBrowser.value
        if (pane == paired.active) return true
        val inactive = paired.inactive ?: return false
        val current = _state.value
        if (current.isSelectionMode || conflict.value != null || pastePreparing) return false
        // A pending debounce may not yet have committed the query's new rows.
        val pendingQuery = searchDebounce?.isActive == true
        // Flush only the search/list/navigation belonging to the departing pane.
        ++loadToken
        ++revealRevision
        ++paneGeneration
        silentRefreshJob?.cancel()
        searchDebounce?.cancel()
        searchDebounce = null
        searchJob?.cancel()
        searchGate = null
        searchJob = null
        ++folderSizeRequest
        activeFolderSizeKey = null
        folderDisplayDeadline?.cancel()
        folderDisplayDeadline = null
        folderSizeJob?.cancel()
        folderSizeJob = null
        ++selectionSizeRequest
        selectionDisplayDeadline?.cancel()
        selectionDisplayDeadline = null
        selectedSizeJob?.cancel()
        cachedDirPath = null
        cachedDirItems = null
        _refreshing.value = false
        inactiveJob?.cancel()
        // Route checks already issued by either space survive a swipe; only
        // disabling Swipe Spaces discards the hidden space's request.
        ++inactiveRevision
        val nextEpoch = paired.activeEpoch + 1
        val next = current.withPaneNavigation(inactive).copy(paneEpoch = nextEpoch)
        val departed = if (pendingQuery) {
            val parsed = parseSearchQuery(current.query)
            val deep = parsed.requiresDeepSearch(searchOptions(current))
            current.asInactivePane().copy(items = emptyList(), searchDeep = deep,
                searchStopped = deep, isLoading = !deep)
        } else current.asInactivePane()
        _dualBrowser.value = DualBrowserState(pane, departed, nextEpoch)
        _state.value = next
        _folderSize.value = FolderSizeState()
        if (next.isLoading && !next.searchDeep) refresh(refreshOther = false)
        if (departed.isLoading && !departed.searchDeep) refreshInactivePane()
        syncInactiveWatcher()
        return true
    }

    private fun cancelPaneNavigation(pane: BrowserPane) {
        paneNavigation.invalidate(pane)
        paneNavigationJobs.remove(pane)?.cancel()
    }

    internal fun cancelInactiveNavigation() = cancelHiddenPaneNavigation(_dualBrowser.value.active.other())

    internal fun cancelHiddenPaneNavigation(pane: BrowserPane) {
        // A fold effect can arrive after a toolbar handoff. Never cancel the
        // request of the pane that is actually visible now.
        if (_dualBrowser.value.active != pane) cancelPaneNavigation(pane)
    }

    internal fun isInactiveBrowserPane(pane: BrowserPane, directory: File): Boolean {
        val pair = _dualBrowser.value
        return pair.active != pane && pair.inactive?.currentDir == directory
    }

    /** A folder or Parent folder row in the passive pane is local navigation, not
     * a request to move the global toolbar, search controls or active pane. */
    internal fun navigateInactivePane(pane: BrowserPane, from: File, directory: File): Boolean {
        if (!isInactiveBrowserPane(pane, from) || _state.value.isSelectionMode || conflict.value != null) return false
        requestPaneNavigation(pane, from, directory, requiresIdle = true)
        return true
    }

    private fun requestPaneNavigation(
        pane: BrowserPane, from: File, directory: File, requiresIdle: Boolean
    ) {
        paneNavigationJobs.remove(pane)?.cancel()
        val ticket = paneNavigation.begin(pane, from)
        val policyMode = _state.value.elevationMode
        val policySystemBrowsing = _state.value.systemBrowsing
        paneNavigationJobs[pane] = viewModelScope.launch(Dispatchers.Main) {
            val canEnter = try {
                canNavigateTo(directory)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!canEnter) return@launch
            coroutineContext.ensureActive()
            val pair = _dualBrowser.value
            val current = _state.value
            if (policyMode != current.elevationMode || policySystemBrowsing != current.systemBrowsing ||
                ((requiresIdle || pair.active != pane) && (current.isSelectionMode || conflict.value != null)) ||
                !paneNavigation.claim(ticket, pair.routes(current.currentDir))
            ) return@launch
            if (pair.active == pane) {
                commitNavigateTo(directory)
            } else {
                val saved = pair.inactive ?: return@launch
                _dualBrowser.value = pair.copy(inactive = saved.forInactiveDirectory(directory))
                recordInteraction(directory)
                refreshInactivePane()
                syncInactiveWatcher()
            }
        }
    }

    internal fun navigateInactivePaneUp(pane: BrowserPane, from: File): Boolean {
        if (!canGoUp(from)) return false
        val parent = from.parentFile ?: return false
        return navigateInactivePane(pane, from, parent)
    }

    /** The second listing is ordinary read-only browsing through the same repository.
     * Deep Sift remains single-owner: a departed run is stopped, retaining its snapshot. */
    internal fun refreshInactivePane() {
        val pair = _dualBrowser.value
        val saved = pair.inactive ?: return
        val global = _state.value
        val snapshot = global.withPaneNavigation(saved)
        inactiveJob?.cancel()
        val revision = ++inactiveRevision
        if (!global.isLoading && global.canShareOrdinaryListing(snapshot)) {
            _dualBrowser.value = pair.copy(inactive = snapshot.withOrdinaryListingFrom(global))
            return
        }
        val options = searchOptions(snapshot)
        val parsed = parseSearchQuery(snapshot.query)
        val search = if (!options.searchInArchives && parsed.archiveParts.isNotEmpty()) {
            parsed.copy(nameParts = parsed.nameParts + parsed.archiveParts, archiveParts = emptyList())
        } else parsed
        if (snapshot.searchDeep || search.requiresDeepSearch(options)) {
            // Never start another content scan implicitly; results can be stale after a mutation.
            _dualBrowser.value = pair.copy(inactive = snapshot.asInactivePane().copy(
                items = emptyList(), isLoading = false, searchDeep = true, searchStopped = true))
            return
        }
        _dualBrowser.value = pair.copy(inactive = snapshot.copy(
            items = if (saved.samePaneListing(snapshot)) saved.items else emptyList(), isLoading = true))
        inactiveJob = viewModelScope.launch {
            val result = try {
                val listing = listBrowserDirectory(
                    snapshot.currentDir, snapshot,
                    excludeElevatedFromSearch = !search.isEmpty && options.excludeElevated
                )
                val visible = listing.items.filter {
                    (!snapshot.hideHidden || !it.name.startsWith(".")) &&
                        matchesTypeFilter(it, snapshot.typeFilter) && it.matchesQuickFilter(snapshot.quickFilter) &&
                        (search.isEmpty || it.matchesSearch(search))
                }
                snapshot.copy(items = visible, isLoading = false, accessIssue = listing.accessIssue)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                snapshot.copy(items = emptyList(), isLoading = false)
            }
            val latestPair = _dualBrowser.value
            val latestSaved = latestPair.inactive
            if (revision == inactiveRevision && latestPair.active == pair.active && latestSaved != null) {
                val latest = _state.value.withPaneNavigation(latestSaved)
                if (result.samePaneListing(latest)) {
                    _dualBrowser.value = latestPair.copy(inactive = latest.withOrdinaryListingFrom(result))
                }
            }
        }
    }

    private fun stopInactiveWatcher() {
        inactiveWatcher?.stop()
        inactiveWatcher = null
        inactiveDebounce?.cancel()
        inactiveDebounce = null
    }

    private fun syncInactiveWatcher() {
        val dir = _dualBrowser.value.inactive?.currentDir
        if (!autoRefreshEnabled || !watchingBrowser || dir == null || dir == _state.value.currentDir) {
            stopInactiveWatcher()
            return
        }
        if (inactiveWatcher?.directory == dir.absolutePath) return
        stopInactiveWatcher()
        val created = DirectoryWatcher {
            viewModelScope.launch {
                inactiveDebounce?.cancel()
                inactiveDebounce = launch {
                    delay(WATCH_DEBOUNCE_MILLIS)
                    if (_dualBrowser.value.inactive?.currentDir == dir) refreshInactivePane()
                }
            }
        }
        if (created.watch(dir)) inactiveWatcher = created
    }

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing

    private val _folderSize = MutableStateFlow(FolderSizeState())
    val folderSize: StateFlow<FolderSizeState> = _folderSize

    data class SelectedSizeState(
        val bytes: Long? = 0L,
        val isCalculating: Boolean = false,
        val partial: Boolean = false,
        val limited: Boolean = false
    )

    private val _selectedSize = MutableStateFlow(SelectedSizeState())
    val selectedSize: StateFlow<SelectedSizeState> = _selectedSize
    private val _selectedSizeRevision = MutableStateFlow(0L)
    val selectedSizeRevision: StateFlow<Long> = _selectedSizeRevision

    private var folderSizeJob: Job? = null
    private var selectedSizeJob: Job? = null
    private var selectionDisplayDeadline: Job? = null
    private var folderDisplayDeadline: Job? = null
    @Volatile private var selectionSizeRequest = 0L
    @Volatile private var folderSizeRefreshNonce: Long = 0L
    // One independent bounded walk at a time. Its workers share an IO dispatcher budget;
    // multiple gestures/selection updates cannot multiply the storage thread count.
    private val sizeDispatcher = Dispatchers.IO.limitedParallelism(FOLDER_SCAN_WORKERS)
    private val sizeScanMutex = Mutex()
    @Volatile private var folderSizeRequest = 0L
    private var activeFolderSizeKey: SizeCacheKey? = null
    private var folderSizePolicyKey: SizeAuthority? = null
    private val folderSizeCache = FolderObservationCache<SizeCacheKey>()

    private data class SizeAuthority(
        val elevationMode: String,
        val systemBrowsing: Boolean,
        val hideHidden: Boolean,
        val scopes: ElevatedScopes,
        val safFallback: Boolean,
        val forced: Set<String>,
        val grants: Map<String, Uri>,
        val volumes: List<AppVolume>,
        val allFiles: Boolean
    )
    private data class SizeCacheKey(val path: String, val authority: SizeAuthority)

    private fun sizeAuthority(): SizeAuthority {
        val state = _state.value
        return SizeAuthority(state.elevationMode, state.systemBrowsing, state.hideHidden,
            repo.elevatedScopes ?: ElevatedPolicy.currentScopes(), repo.safAutoFallback,
            repo.safPreferredVolumes.toSet(), safGrants.value.toMap(), repo.safVolumes.toList(),
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                appCtx?.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            } else runCatching { Environment.isExternalStorageManager() }.getOrDefault(false))
    }

    private fun measurementRootIdentity(dir: File): Any? =
        localFolderIdentity(dir) ?: runCatching {
            val stat = android.system.Os.lstat(dir.canonicalPath)
            if (android.system.OsConstants.S_ISDIR(stat.st_mode)) stat.st_dev to stat.st_ino else null
        }.getOrNull()

    private fun verifyFolderAuthority(expected: SizeAuthority): Boolean =
        sizeAuthority() == expected

    private fun folderCacheKey(dir: File): SizeCacheKey {
        val authority = sizeAuthority()
        if (folderSizePolicyKey != authority) {
            folderSizeCache.clear()
            folderSizePolicyKey = authority
        }
        return SizeCacheKey(dir.absolutePath, authority)
    }

    private var cachedDirPath: String? = null
    private var cachedDirItems: List<FileItem>? = null

    internal val undoRedo = UndoRedoManager()
    internal val undoRedoMutex = Mutex()
    private val recentsController = RecentsController(viewModelScope, repo, rootDir)
    private val previewCoordinator = ArchivePreviewCoordinator(viewModelScope, repo)
    private val safVolumeController = SafVolumeController(viewModelScope, repo, rootDir)

    val verifyActive: StateFlow<Boolean> = previewCoordinator.verifyActive
    val tasks: StateFlow<List<ArchiveTask>> = TaskManager.tasks
    val activeTaskCount: StateFlow<Int> = TaskManager.activeCount
    internal val incomingSaveResults = kotlinx.coroutines.channels.Channel<IncomingSaveResult>(
        kotlinx.coroutines.channels.Channel.BUFFERED
    )
    val progressTaskId = MutableStateFlow<Long?>(null)

    internal val _conflict = MutableStateFlow<ConflictRequest?>(null)
    val conflict: StateFlow<ConflictRequest?> = _conflict
    internal var pendingPasteDone: ((Result<Unit>) -> Unit)? = null
    internal var pendingExtractDone: ((Result<Unit>, File) -> Unit)? = null
    internal var pendingExtractContext: Application? = null

    fun hideProgressDialog() {
        progressTaskId.value = null
    }

    fun showProgressDialog() {
        progressTaskId.value = tasks.value.firstOrNull { it.isActive }?.id
    }

    val preview: StateFlow<ArchivePreviewUiState> = previewCoordinator.preview
    val verify: StateFlow<VerifyUiState> = previewCoordinator.verify

    private var lastShownOpRevision = 0L

    fun consumeUndoRedoPillRevision(revision: Long): Boolean {
        if (revision <= 0L || revision == lastShownOpRevision) return false
        lastShownOpRevision = revision
        return true
    }

    private var settingsRepo: SettingsRepository? = null
    private var favoritesJob: Job? = null
    private var settingsJob: Job? = null

    private val _defaultCompressFormat = MutableStateFlow(CompressFormat.ZIP)
    val defaultCompressFormat: StateFlow<CompressFormat> = _defaultCompressFormat

    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory: StateFlow<List<String>> = _searchHistory

    private var appSettings: AppSettings = AppSettings()

    fun defaultCompressionLevelFor(format: CompressFormat): Int = compressionLevelFor(format)

    internal fun compressionLevelFor(format: CompressFormat): Int {
        if (CompressionLevels.spec(format) == null) return -1
        return CompressionLevels.clamp(format, appSettings.compressionLevel(format))
    }

    fun bindFavorites(repo: SettingsRepository) {
        settingsRepo = repo
        favoritesJob?.cancel()
        favoritesJob = viewModelScope.launch {
            repo.favorites.collect { favs -> _state.update { it.copy(favorites = favs) } }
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

    suspend fun toggleFavorite(path: String): Boolean = settingsRepo?.toggleFavorite(path) ?: false
    suspend fun addFavorites(paths: Collection<String>): Int = settingsRepo?.addFavorites(paths) ?: 0
    suspend fun removeFavorites(paths: Collection<String>): Int = settingsRepo?.removeFavorites(paths) ?: 0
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
        previewCoordinator.openPreview(file, password, elevationEngine(), _state.value.elevationMode)
    }

    fun closePreview() = previewCoordinator.closePreview()

    fun verifyArchive(file: File, password: String = "") {
        recordInteraction(file)
        previewCoordinator.verifyArchive(file, password, elevationEngine(), _state.value.elevationMode)
    }

    fun closeVerify() = previewCoordinator.closeVerify()

    @StringRes
    fun archiveOpMessage(e: Throwable?, @StringRes successText: Int, @StringRes failureText: Int): Int =
        archiveOpMessageImpl(e, successText, failureText)

    fun cancelArchiveOp() {
        previewCoordinator.cancelActiveVerify()
        progressTaskId.value?.let { TaskManager.cancel(it) }
    }

    fun cancelArchiveOp(context: Context) {
        progressTaskId.value?.let { TaskManager.cancel(it) }
    }

    var clipboard by mutableStateOf<Pair<List<File>, Boolean>?>(null)
        private set

    internal fun updateClipboard(value: Pair<List<File>, Boolean>?) {
        clipboardVersion++
        clipboard = value
    }

    private var initialized = false
    private var loadToken = 0
    private var revealRevision = 0L
    private val deepSearch = DeepSearch(repo) { appCtx?.filesDir?.let(::privateTrashRoot) }
    private var searchJob: Job? = null
    private var searchGate: SearchRoundGate? = null
    private var searchDebounce: Job? = null
    private var searchSettings = SearchSettings()

    fun setSearchSettings(settings: SearchSettings) {
        if (searchSettings == settings) return
        searchSettings = settings
        if (_state.value.query.isNotBlank()) refresh() else refreshInactivePane()
    }

    val volumes: StateFlow<List<AppVolume>> = safVolumeController.volumes

    internal var appCtx: Application? = null
        private set
    private var historyRepo: HistoryRepository? = null
    internal var trashRepo: TrashRepository? = null
    private var historyEnabled = true
    private var autoRefreshEnabled = false
    private var watcher: DirectoryWatcher? = null
    private var watchingBrowser = false
    private var watchDebounce: Job? = null
    private var watchBurstStartedAt = 0L

    val recents: StateFlow<List<FileItem>> = recentsController.recents
    val recentsScanning: StateFlow<Boolean> = recentsController.recentsScanning
    val recentsScanned: StateFlow<Int> = recentsController.recentsScanned
    val recentsCapped: StateFlow<Boolean> = recentsController.recentsCapped

    val safGrants: StateFlow<Map<String, Uri>> = safVolumeController.safGrants
    val forcedSaf: StateFlow<Set<String>> = safVolumeController.forcedSaf
    val safAutoFallback: StateFlow<Boolean> = safVolumeController.safAutoFallback
    val grantRequest: StateFlow<AppVolume?> = safVolumeController.grantRequest

    suspend fun initialize(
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
        val ctx = appContext.applicationContext as? Application
            ?: error("Application context unavailable")
        val dir = if (initialPath != null) {
            withContext(Dispatchers.IO) { File(initialPath).takeIf { it.isDirectory } } ?: rootDir
        } else {
            rootDir
        }
        // Settings changes can cancel initialization while resolving the saved path.
        // Do not mark the browser initialized until the directory and controllers are ready.
        if (initialized) return
        appCtx = ctx
        historyRepo = HistoryRepository.get(ctx)
        trashRepo = TrashRepository.get(ctx)
        if (repo.tempDir == null) {
            bestEffort { repo.tempDir = ctx.cacheDir }
        }
        typeFilterDefault = typeFilter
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
        safVolumeController.bind(
            ctx = ctx,
            safAutoFallback = safAutoFallback,
            currentDirProvider = { _state.value.currentDir },
            onCurrentDirMissing = { navigateTo(it) },
            onReadGrantsChanged = {
                invalidateFolderSize(recompute = folderSizeJob?.isActive == true)
                refreshInactivePane()
            }
        )
        refresh()
        initialized = true
    }

    fun ensureFolderSize(dir: File = _state.value.currentDir, forceRecompute: Boolean = false) {
        if (dir != _state.value.currentDir) return
        val key = folderCacheKey(dir)
        val current = _folderSize.value
        if (!shouldRequestFolderMeasurement(activeFolderSizeKey == key,
            folderSizeJob?.isActive == true, current.bytes != null && !current.isCalculating, forceRecompute)
        ) return
        val request = ++folderSizeRequest
        val nonce = folderSizeRefreshNonce
        folderSizeJob?.cancel()
        folderDisplayDeadline?.cancel()
        activeFolderSizeKey = key
        _folderSize.value = FolderSizeState(path = key.path, isCalculating = true)
        folderDisplayDeadline = viewModelScope.launch {
            delay(30_000L)
            if (ownsFolderMeasurement(request, folderSizeRequest, nonce, folderSizeRefreshNonce,
                    key.path, _state.value.currentDir.absolutePath) && _folderSize.value.isCalculating
            ) {
                ++folderSizeRequest
                folderSizeJob?.cancel()
                folderSizeJob = null
                _folderSize.update {
                    if (verifyFolderAuthority(key.authority)) it.copy(isCalculating = false, limited = true)
                    else FolderSizeState(path = key.path)
                }
            }
        }
        folderSizeJob = viewModelScope.launch(sizeDispatcher) {
            val identity = measurementRootIdentity(dir)
            val previous = folderSizeCache.previous(key, identity, SystemClock.elapsedRealtime())
            if (previous != null && request == folderSizeRequest && nonce == folderSizeRefreshNonce &&
                verifyFolderAuthority(key.authority)) {
                _folderSize.update { state ->
                    if (request == folderSizeRequest && nonce == folderSizeRefreshNonce &&
                        state.path == key.path && state.isCalculating
                    ) state.copy(lastMeasuredBytes = previous.bytes) else state
                }
            }
            var observation: FolderScanObservation? = null
            val measured = try {
                sizeScanMutex.withLock {
                    calculateRecursiveFolderSize(dir, key.authority, previous?.directoryHints.orEmpty(),
                        onObservation = { observation = it },
                        onProgress = { progress ->
                            _folderSize.update { state ->
                                if (ownsFolderMeasurement(request, folderSizeRequest, nonce, folderSizeRefreshNonce,
                                    key.path, state.path) && state.isCalculating) state.copy(bytes = progress.bytes, skipped = progress.skipped,
                                    limited = progress.limited) else state
                            }
                        })
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                observation = null
                FolderMeasurement(0L, skipped = 1)
            }
            val afterIdentity = measurementRootIdentity(dir)
            withContext(Dispatchers.Main.immediate) {
                if (!ownsFolderMeasurement(request, folderSizeRequest, nonce, folderSizeRefreshNonce,
                    key.path, _state.value.currentDir.absolutePath)
                ) return@withContext
                folderDisplayDeadline?.cancel()
                folderDisplayDeadline = null
                if (!verifyFolderAuthority(key.authority)) {
                    activeFolderSizeKey = null
                    _folderSize.value = FolderSizeState(path = key.path)
                    return@withContext
                }
                val stable = identity != null && identity == afterIdentity
                val result = if (identity != null && !stable) {
                    measured.copy(bytes = 0L, skipped = measured.skipped + 1)
                } else measured
                observation?.let {
                    folderSizeCache.store(key, afterIdentity.takeIf { stable }, SystemClock.elapsedRealtime(),
                        it.copy(measured = result))
                }
                _folderSize.value = FolderSizeState(key.path,
                    result.displayBytes,
                    skipped = result.skipped, limited = result.limited)
            }
        }
    }

    fun updateSelectedSize(items: List<FileItem>) {
        val request = ++selectionSizeRequest
        selectedSizeJob?.cancel()
        selectedSizeJob = null
        selectionDisplayDeadline?.cancel()
        selectionDisplayDeadline = null
        if (items.isEmpty()) {
            _selectedSize.value = SelectedSizeState()
            return
        }
        if (_state.value.isLoading) {
            // No reader is running yet. A follow-up list revision will start one.
            _selectedSize.value = SelectedSizeState(bytes = null)
            return
        }
        val files = items.asSequence().filterNot { it.isDirectory }
            .fold(FolderMeasurement(0L)) { measured, item ->
                measured.plusMeasurement(selectedFileMeasurement(item.size))
            }
        val dirs = items.filter { it.isDirectory }.map { it.file }
        fun display(value: FolderMeasurement, calculating: Boolean) = SelectedSizeState(
            bytes = value.displayBytes,
            isCalculating = calculating,
            partial = value.exactBytes == null || calculating,
            limited = value.limited
        )
        if (dirs.isEmpty()) {
            _selectedSize.value = display(files, false)
            return
        }
        val nonce = folderSizeRefreshNonce
        val authority = sizeAuthority()
        fun ownsRequest() = request == selectionSizeRequest && nonce == folderSizeRefreshNonce
        _selectedSize.value = display(files, true)
        // The provider may not cooperate with cancellation immediately. Bound the
        // visible wait independently; stale workers cannot overwrite the final UI.
        selectionDisplayDeadline = viewModelScope.launch {
            delay(20_000L)
            if (ownsRequest() && _selectedSize.value.isCalculating) {
                ++selectionSizeRequest
                selectedSizeJob?.cancel()
                selectedSizeJob = null
                _selectedSize.update { state ->
                    if (sizeAuthority() == authority) state.copy(isCalculating = false, partial = true, limited = true,
                        bytes = state.bytes?.takeIf { it > 0L })
                    else SelectedSizeState(bytes = null)
                }
            }
        }
        selectedSizeJob = viewModelScope.launch {
            var running = files
            var usedNonlocal = false
            for (dir in dirs) {
                coroutineContext.ensureActive()
                val directory = try {
                    withContext(sizeDispatcher) {
                        sizeScanMutex.withLock {
                            var observation: FolderScanObservation? = null
                            val measured = calculateRecursiveFolderSize(dir, authority, onObservation = { observation = it })
                            measured to (observation?.usedNonlocal != false)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Unknown route: suppress any partial result, just as for
                    // an incomplete nonlocal measurement.
                    FolderMeasurement(0L, skipped = 1) to true
                }
                if (!ownsRequest()) return@launch
                if (sizeAuthority() != authority) {
                    selectionDisplayDeadline?.cancel()
                    _selectedSize.value = SelectedSizeState(bytes = null)
                    return@launch
                }
                usedNonlocal = usedNonlocal || directory.second
                running = running.plusMeasurement(directory.first)
                // Preserve the existing exact-only rule for nonlocal files.
                // No protected partial totals are exposed by this change.
                if (usedNonlocal && running.exactBytes == null) {
                    selectionDisplayDeadline?.cancel()
                    _selectedSize.value = SelectedSizeState(bytes = null, partial = true, limited = running.limited)
                    return@launch
                }
                _selectedSize.value = display(running, true)
            }
            if (ownsRequest()) {
                selectionDisplayDeadline?.cancel()
                selectionDisplayDeadline = null
                _selectedSize.value = display(running, false)
            }
        }
    }

    internal fun invalidateFolderSize(recompute: Boolean = false) {
        folderSizeRefreshNonce++
        ++folderSizeRequest
        activeFolderSizeKey = null
        // Scope changes remove all historical observations. Ordinary file mutations retain
        // last observed local values only as historical hints, never as current totals.
        val authority = sizeAuthority()
        if (folderSizePolicyKey != authority) {
            folderSizeCache.clear()
            folderSizePolicyKey = authority
        }
        folderDisplayDeadline?.cancel()
        folderDisplayDeadline = null
        ++selectionSizeRequest
        selectionDisplayDeadline?.cancel()
        selectionDisplayDeadline = null
        folderSizeJob?.cancel()
        folderSizeJob = null
        selectedSizeJob?.cancel()
        selectedSizeJob = null
        _selectedSize.value = SelectedSizeState(bytes = null)
        _selectedSizeRevision.value++
        val dir = _state.value.currentDir
        if (recompute) ensureFolderSize(dir, forceRecompute = true)
        else _folderSize.value = FolderSizeState(path = dir.absolutePath)
    }

    private suspend fun calculateRecursiveFolderSize(
        root: File,
        authority: SizeAuthority,
        priorDirectories: Set<String> = emptySet(),
        onObservation: (FolderScanObservation) -> Unit = {},
        onProgress: (FolderMeasurement) -> Unit = {}
    ): FolderMeasurement {
        val engine = elevationEngineFor(authority.elevationMode)
        fun authorityStillMatches(): Boolean = _state.value.elevationMode == authority.elevationMode &&
            _state.value.systemBrowsing == authority.systemBrowsing && _state.value.hideHidden == authority.hideHidden &&
            (repo.elevatedScopes ?: ElevatedPolicy.currentScopes()) == authority.scopes &&
            repo.safAutoFallback == authority.safFallback && repo.safPreferredVolumes == authority.forced &&
            repo.safVolumes == authority.volumes && safGrants.value == authority.grants
        return scanBrowserFolder(
            root = root,
            routeFor = { dir ->
                if (!authorityStillMatches()) throw IOException("Storage authority changed")
                when {
                    authority.forced.isNotEmpty() && repo.useSafFirst(dir) -> SizeReadRoute.SAF
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        isAndroidDataOrObbPath(dir.absolutePath) && !isOwnAppExternalDataPath(dir.absolutePath) ->
                        SizeReadRoute.SCOPED
                    engine != null && authority.systemBrowsing && isAndroidSystemPath(dir.absolutePath) &&
                        repo.canUseElevatedForPath(dir.absolutePath, write = false) -> SizeReadRoute.SCOPED
                    else -> SizeReadRoute.LOCAL
                }
            },
            readGranted = { dir, route ->
                if (!authorityStillMatches()) null else {
                    val entries = if (route != SizeReadRoute.SAF && engine != null &&
                        repo.canUseElevatedForPath(dir.absolutePath, write = false)
                    ) engine.listForMeasurement(dir) else null
                    entries?.asSequence()?.map {
                        FolderSizeChild(it.file, when {
                            it.symbolicLink == null -> -1L
                            it.isDirectory -> null
                            else -> it.size
                        }, skipLink = it.symbolicLink == true)
                    } ?: repo.safItemsFor(dir, requireFileSizes = true, maxEntries = MAX_MEASUREMENT_CHILDREN)?.asSequence()?.map {
                        FolderSizeChild(it.file, if (it.isDirectory) null else it.size)
                    }
                }
            },
            onProgress = onProgress,
            priorDirectories = priorDirectories,
            onObservation = onObservation
        )
    }

    fun refreshVolumes() = safVolumeController.refreshVolumes(appCtx)
    fun loadRecents(force: Boolean = false) =
        recentsController.loadRecents(appCtx, volumes.value, ::elevationEngine, _state.value.hideHidden, force)
    fun refreshRecents() = loadRecents(force = true)
    fun currentVolumeRoot(): File = safVolumeController.currentVolumeRoot(_state.value.currentDir)
    fun switchVolume(v: AppVolume) = navigateTo(v.root)
    fun forgetGrant(volumeId: String) {
        safVolumeController.forgetGrant(volumeId)
        invalidateFolderSize()
    }
    fun setForceSaf(volumeId: String, force: Boolean) = safVolumeController.setForceSaf(volumeId, force)
    fun syncSafPrefs(value: Boolean) {
        val changed = repo.safAutoFallback != value
        safVolumeController.syncSafPrefs(value)
        if (changed) {
            invalidateFolderSize()
            refresh()
        }
    }
    suspend fun onTreeGranted(uri: Uri, volumeId: String) =
        safVolumeController.onTreeGranted(uri, volumeId, appCtx)
    fun dismissGrantRequest() = safVolumeController.dismissGrantRequest()
    internal fun maybeRequestGrant(result: Result<Unit>, directory: File = _state.value.currentDir) =
        safVolumeController.maybeRequestGrant(result, directory)

    fun setElevationMode(value: String) {
        if (_state.value.elevationMode == value) return
        _state.value = _state.value.copy(elevationMode = value, fileReveal = null)
        invalidateFolderSize()
        refresh()
    }

    fun setTempDir(dir: File) {
        repo.tempDir = dir
    }

    internal fun elevationEngine(): ElevatedFS? = elevationEngineFor(_state.value.elevationMode)

    suspend fun stageFileForExternal(file: File): Result<File> =
        repo.stageForOpen(file, elevationEngine())

    fun applyExplorerPrefs(sortBy: SortBy, ascending: Boolean, viewMode: ViewMode, foldersFirst: Boolean) {
        val s = _state.value
        if (s.sortBy == sortBy && s.ascending == ascending && s.viewMode == viewMode && s.foldersFirst == foldersFirst) return
        _state.value = s.copy(sortBy = sortBy, ascending = ascending, viewMode = viewMode, foldersFirst = foldersFirst)
        refresh()
    }

    fun setHideHidden(value: Boolean) {
        if (_state.value.hideHidden == value) return
        _state.value = _state.value.copy(hideHidden = value, fileReveal = null)
        invalidateFolderSize()
        refresh()
    }

    fun setAutoRefresh(value: Boolean) {
        autoRefreshEnabled = value
        if (!value) stopWatching()
    }

    fun startWatching() {
        if (!autoRefreshEnabled) return
        val dir = _state.value.currentDir
        if (watcher?.directory == dir.absolutePath) {
            syncInactiveWatcher()
            return
        }
        stopWatching()
        watchingBrowser = true
        val created = DirectoryWatcher { onWatchedDirectoryChanged() }
        if (created.watch(dir)) watcher = created
        syncInactiveWatcher()
    }

    fun stopWatching() {
        watchingBrowser = false
        stopInactiveWatcher()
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

    private var silentRefreshJob: Job? = null

    private fun silentRefresh() {
        val s = _state.value
        if (_refreshing.value || s.isLoading) return
        if (s.searchDeep && s.query.isNotBlank()) return
        val dir = s.currentDir
        silentRefreshJob?.cancel()
        silentRefreshJob = viewModelScope.launch {
            val missingFallback = withContext(Dispatchers.IO) {
                if (dir.exists()) null else {
                    var ancestor = dir.parentFile
                    while (ancestor != null && !ancestor.exists()) ancestor = ancestor.parentFile
                    Pair(true, ancestor?.takeIf { it.isDirectory })
                }
            }
            if (_state.value.currentDir != dir) return@launch
            if (missingFallback != null) {
                val fallbackDir = missingFallback.second
                if (fallbackDir != null) navigateTo(fallbackDir) else refresh()
                return@launch
            }
            invalidateFolderSize(recompute = folderSizeJob?.isActive == true)
            refresh(silent = true)
        }
    }

    fun refresh(silent: Boolean = false, pullToRefresh: Boolean = false, refreshOther: Boolean = true,
        reusePullMeasurement: Boolean = false) {
        val s = _state.value
        val token = ++loadToken
        searchJob?.cancel()
        searchJob = null
        searchGate = null
        val options = searchOptions(s)
        val parsed = parseSearchQuery(s.query)
        val search = if (!options.searchInArchives && parsed.archiveParts.isNotEmpty()) {
            parsed.copy(nameParts = parsed.nameParts + parsed.archiveParts, archiveParts = emptyList())
        } else {
            parsed
        }
        val deep = search.requiresDeepSearch(options)
        val other = _dualBrowser.value.inactive
        // Identical visible listings share the active request. Different folders refresh
        // independently, even if Sift waits for the user at a pause boundary.
        val shareListing = refreshOther && other != null && !deep &&
            s.canShareOrdinaryListing(s.withPaneNavigation(other))
        if (refreshOther && other != null && !shareListing) refreshInactivePane()
        val gate = if (deep) SearchRoundGate() else null
        searchGate = gate
        _state.value = s.copy(
            isLoading = deep || !silent || s.isLoading,
            items = if (deep && !s.isSelectionMode) emptyList() else s.items,
            searchDeep = deep,
            searchPhase = gate?.phase?.value,
            searchStopped = false,
            searchFailed = false,
            searchCompletedAtMillis = null,
            searchScanned = 0,
            searchCapped = false,
            searchSkippedEncrypted = 0,
            searchSkippedLimited = 0
        )
        if (pullToRefresh) {
            _refreshing.value = true
            ensureFolderSize(s.currentDir, forceRecompute = !reusePullMeasurement)
        }
        fun selectionFor(current: BrowserUiState, list: List<FileItem>): Set<String> =
            if (current.isSelectionMode) {
                val visible = list.mapTo(HashSet()) { it.file.absolutePath }
                current.selected.intersect(visible)
            } else emptySet()
        searchJob = viewModelScope.launch {
            try {
                if (deep) {
                    val elevated = elevationEngine()
                    fun visible(items: List<FileItem>) = items.filter {
                        matchesTypeFilter(it, s.typeFilter) && it.matchesQuickFilter(s.quickFilter)
                    }
                    checkNotNull(gate)
                    fun publish(result: DeepSearchResult, finished: Boolean) {
                        if (token != loadToken) return
                        val rows = visible(result.items)
                        _state.update {
                            // An incomplete batch cannot determine which selected files still match.
                            val keepSelection = !finished && it.isSelectionMode
                            val selected = if (keepSelection) it.selected else selectionFor(it, rows)
                            it.copy(
                                items = if (keepSelection) it.items else rows,
                                isLoading = !finished,
                                searchDeep = true,
                                searchPhase = if (finished) null else gate.phase.value,
                                searchCompletedAtMillis = if (finished) SystemClock.elapsedRealtime() else null,
                                searchScanned = result.scanned,
                                searchCapped = result.capped,
                                searchSkippedEncrypted = result.skippedEncrypted,
                                searchSkippedLimited = result.skippedLimited,
                                selected = selected,
                                isSelectionMode = selected.isNotEmpty(),
                                accessIssue = null
                            )
                        }
                    }
                    val result = deepSearch.runInteractive(s.currentDir, search, options, elevated, gate) { snapshot ->
                        withContext(Dispatchers.Main.immediate) { publish(snapshot, finished = false) }
                    }
                    publish(result, finished = true)
                } else {
                    val listing = listBrowserDirectory(
                        s.currentDir, s,
                        excludeElevatedFromSearch = !search.isEmpty && options.excludeElevated
                    )
                    val items = listing.items
                        .asSequence()
                        .filter {
                            val revealed = s.fileReveal?.matches(it, s.currentDir) == true
                            revealed || ((!s.hideHidden || !it.name.startsWith(".")) &&
                                matchesTypeFilter(it, s.typeFilter) && it.matchesQuickFilter(s.quickFilter))
                        }
                        .filter { search.isEmpty || it.matchesSearch(search) }
                        .toList()
                    if (token != loadToken) return@launch
                    if (search.isEmpty && s.quickFilter == null && s.fileReveal == null) {
                        cachedDirPath = s.currentDir.absolutePath
                        cachedDirItems = items
                    }
                    _state.update {
                        val selected = selectionFor(it, items)
                        it.copy(
                            items = items,
                            isLoading = false,
                            searchDeep = false,
                            searchScanned = 0,
                            searchCapped = false,
                            selected = selected,
                            isSelectionMode = selected.isNotEmpty(),
                            accessIssue = listing.accessIssue
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (token == loadToken) _state.update {
                    it.copy(isLoading = false, searchPhase = null, searchFailed = deep, searchCompletedAtMillis = null)
                }
            } finally {
                if (token == loadToken) {
                    searchGate = null
                    _refreshing.value = false
                    if (shareListing) refreshInactivePane()
                }
            }
        }
    }

    fun pauseDeepSearch() {
        val gate = searchGate ?: return
        gate.pause()
        _state.update { it.copy(searchPhase = DeepSearchPhase.PAUSED) }
    }

    fun continueDeepSearch() {
        val gate = searchGate ?: return
        gate.resume()
        _state.update { it.copy(searchPhase = gate.phase.value) }
    }

    fun stopDeepSearch() {
        if (searchGate == null) return
        ++loadToken
        searchGate = null
        searchJob?.cancel()
        searchJob = null
        _refreshing.value = false
        // Partial results remain available; cancellation invalidates all late callbacks.
        _state.update { it.copy(isLoading = false, searchPhase = null, searchStopped = true, searchCompletedAtMillis = null) }
    }

    private suspend fun listBrowserDirectory(
        dir: File,
        snapshot: BrowserUiState,
        excludeElevatedFromSearch: Boolean = false
    ): DirectoryListingResult = listSearchScopedDirectory(dir, excludeElevatedFromSearch) { allowElevation ->
        val elevated = if (allowElevation) elevationEngineFor(snapshot.elevationMode) else null
        val restricted = isAndroidDataOrObbPath(dir.absolutePath) &&
            !isOwnAppExternalDataPath(dir.absolutePath)
        val system = snapshot.systemBrowsing && snapshot.elevationMode != "off" && isSystemPath(dir)
        repo.listDirWithStatus(
            dir, snapshot.sortBy, snapshot.ascending, snapshot.foldersFirst, elevated,
            elevatedFirst = elevated != null && (system || restricted),
            elevationMode = if (allowElevation) snapshot.elevationMode else "off"
        )
    }

    /** Navigate only to a folder that actually contains the requested file.
     * Use the normal authorized local/SAF/elevated listing, not File.exists alone. */
    suspend fun revealFileInFolder(file: File): Boolean {
        val parent = file.takeIf { it.isAbsolute }?.parentFile ?: return false
        val revision = ++revealRevision
        val previous = _state.value
        val listing = try {
            listBrowserDirectory(parent, previous)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        coroutineContext.ensureActive()
        val current = _state.value
        if (revision != revealRevision ||
            current.currentDir != previous.currentDir ||
            current.elevationMode != previous.elevationMode ||
            current.systemBrowsing != previous.systemBrowsing ||
            !listing.items.hasRevealFile(file)
        ) return false
        cancelPaneNavigation(_dualBrowser.value.active)
        searchDebounce?.cancel()
        searchDebounce = null
        commitNavigateTo(parent, BrowserFileReveal(file.absolutePath, revision))
        return true
    }

    fun completeFileReveal(revision: Long, found: Boolean) {
        _state.update { state ->
            state.copy(fileReveal = state.fileReveal.afterCompletion(revision, found))
        }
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
        elevationMode = s.elevationMode,
        excludeElevated = (repo.elevatedScopes ?: ElevatedPolicy.currentScopes()).excludeFromSearch
    )

    fun canBrowseSystem(): Boolean = _state.value.systemBrowsing && _state.value.elevationMode != "off"
    fun isSystemPath(dir: File): Boolean = deepestVolumeFor(dir, volumes.value) == null

    fun canGoUp(): Boolean = canGoUp(_state.value.currentDir)

    internal fun canGoUp(current: File): Boolean {
        if (canBrowseSystem()) return current.parentFile != null
        if (current.absolutePath == safVolumeController.currentVolumeRoot(current).absolutePath) return false
        return current.parentFile != null
    }

    fun showsUpArrow(): Boolean = canBrowseSystem() && canGoUp() && isSystemPath(_state.value.currentDir)

    fun setSystemBrowsing(value: Boolean) {
        if (_state.value.systemBrowsing == value) return
        _state.value = _state.value.copy(systemBrowsing = value, fileReveal = null)
        invalidateFolderSize()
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

    private suspend fun isSafAccessibleDir(dir: File): Boolean {
        val bridge = repo.safBridge ?: return false
        val vols = repo.safVolumes.ifEmpty { volumes.value }
        if (vols.isEmpty()) return false
        return bridge.hasGrantFor(dir, vols)
    }

    suspend fun canNavigateTo(dir: File): Boolean {
        val elevatedAndroidDir = dir.isAbsolute &&
            _state.value.elevationMode != "off" &&
            isAndroidDataOrObbPath(dir.absolutePath) &&
            repo.canUseElevatedForPath(dir.absolutePath, write = false)
        if ((canBrowseSystem() && dir.isAbsolute) || elevatedAndroidDir) return true
        val isLocalDir = withContext(Dispatchers.IO) { dir.isDirectory }
        if (isLocalDir) return true
        return isSafAccessibleDir(dir)
    }

    fun navigateTo(dir: File) {
        ++revealRevision
        val pair = _dualBrowser.value
        requestPaneNavigation(pair.active, _state.value.currentDir, dir, requiresIdle = false)
    }

    private fun commitNavigateTo(dir: File, reveal: BrowserFileReveal? = null) {
        // A query debounced in the departed directory must not restart a
        // listing after this route commits.
        searchDebounce?.cancel()
        searchDebounce = null
        if (reveal == null) ++revealRevision
        ++paneGeneration
        cachedDirPath = null
        cachedDirItems = null
        ++folderSizeRequest
        activeFolderSizeKey = null
        folderSizeJob?.cancel()
        folderSizeJob = null
        _folderSize.value = FolderSizeState()
        _state.update {
            it.copy(
                currentDir = dir, selected = emptySet(), isSelectionMode = false, query = "",
                fileReveal = reveal,
                quickFilter = if (reveal != null) null else it.quickFilter,
                items = if (reveal != null || dir != it.currentDir) emptyList() else it.items,
                accessIssue = if (reveal != null || dir != it.currentDir) null else it.accessIssue,
                isLoading = reveal != null || dir != it.currentDir || it.isLoading
            )
        }
        recordInteraction(dir)
        refresh(refreshOther = false)
    }

    fun navigateUp(): Boolean {
        val parent = _state.value.currentDir.parentFile ?: return false
        if (!canGoUp()) return false
        navigateTo(parent)
        return true
    }

    fun toggleSelect(path: String) {
        ++paneGeneration
        _state.update { s ->
            val newSel = if (s.selected.contains(path)) s.selected - path else s.selected + path
            s.copy(selected = newSel, isSelectionMode = newSel.isNotEmpty())
        }
    }

    fun setSelection(paths: Set<String>) {
        if (_state.value.selected != paths) ++paneGeneration
        _state.update { s ->
            if (s.selected == paths) s else s.copy(selected = paths, isSelectionMode = paths.isNotEmpty())
        }
    }

    fun selectAll() {
        ++paneGeneration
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
        ++paneGeneration
        _state.update { s ->
            val all = s.items.map { it.file.absolutePath }.toSet()
            val inverted = all - s.selected
            s.copy(selected = inverted, isSelectionMode = inverted.isNotEmpty())
        }
    }

    fun clearSelection() {
        if (_state.value.selected.isNotEmpty()) ++paneGeneration
        _state.update { it.copy(selected = emptySet(), isSelectionMode = false) }
    }

    fun setSort(sort: SortBy) {
        val s = _state.value
        if (s.sortBy == sort) return
        _state.value = s.copy(sortBy = sort)
        persistExplorerPrefs(sort = sort)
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

    /** A settings change supplies the next new pane's default. Existing split
     * panes keep their local choices, including the visible pane after folding
     * or disabling Dual Mode. */
    fun applyDefaultTypeFilter(filter: TypeFilter) {
        typeFilterDefault = filter
        if (_dualBrowser.value.inactive != null) return
        if (_state.value.typeFilter == filter) return
        _state.value = _state.value.copy(typeFilter = filter, fileReveal = null)
        refresh(refreshOther = false)
    }

    fun setTypeFilter(filter: TypeFilter) {
        if (_state.value.typeFilter == filter) return
        _state.value = _state.value.copy(typeFilter = filter, fileReveal = null)
        if (_dualBrowser.value.inactive == null) {
            typeFilterDefault = filter
            settingsRepo?.let { repo -> viewModelScope.launch { repo.setDefaultTypeFilter(filter) } }
        }
        refresh(refreshOther = false)
    }

    fun setQuickFilter(filter: BrowserQuickFilter?) {
        if (_state.value.quickFilter == filter) return
        _state.value = _state.value.copy(quickFilter = filter, fileReveal = null)
        refresh(refreshOther = false)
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
        // Invalidate immediately, not 300 ms later: a slow archive may finish during debounce.
        ++loadToken
        searchJob?.cancel()
        searchJob = null
        searchGate = null
        _refreshing.value = false
        if (q.isEmpty()) {
            val currentPath = _state.value.currentDir.absolutePath
            val cached = if (cachedDirPath == currentPath) cachedDirItems else null
            _state.update { s ->
                s.copy(
                    query = "",
                    fileReveal = null,
                    items = cached ?: if (s.searchDeep && !s.isSelectionMode) emptyList() else s.items,
                    isLoading = cached == null && s.searchDeep,
                    searchDeep = false,
                    searchPhase = null,
                    searchStopped = false,
                    searchFailed = false,
                    searchCompletedAtMillis = null,
                    searchScanned = 0,
                    searchCapped = false,
                    searchSkippedEncrypted = 0,
                    searchSkippedLimited = 0
                )
            }
            refresh(silent = true, refreshOther = false)
            return
        }
        _state.update { s ->
            s.copy(
                query = q,
                fileReveal = null,
                items = if (s.searchDeep && !s.isSelectionMode) emptyList() else s.items,
                isLoading = s.searchDeep || s.isLoading,
                searchPhase = null,
                searchStopped = false,
                searchFailed = false,
                searchCompletedAtMillis = null,
                searchScanned = 0,
                searchCapped = false,
                searchSkippedEncrypted = 0,
                searchSkippedLimited = 0
            )
        }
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
            refresh(silent = !willBeDeep, pullToRefresh = false, refreshOther = false)
        }
    }

    // Clipboard, file operations, and undo/redo delegates (BrowserClipboardActions.kt)
    fun copySelection() = copySelectionImpl()
    fun cutSelection() = cutSelectionImpl()
    fun cancelClipboard() { updateClipboard(null) }

    fun clearSessionState() {
        clipboard = null
        undoRedo.clear()
        syncUndoRedoState(bumpRevision = false)
    }

    fun paste(onDone: (Result<Unit>) -> Unit = {}) = pasteImpl(onDone)
    fun resolveConflict(policy: ConflictPolicy) = resolveConflictImpl(policy)
    fun dismissConflict() = dismissConflictImpl()
    fun deleteSelection(onDone: (Result<Unit>) -> Unit = {}) = deleteSelectionImpl(onDone)
    fun deleteFile(file: File, onDone: (Result<Unit>) -> Unit = {}) = deleteFiles(listOf(file), onDone)
    fun deleteFiles(files: List<File>, onDone: (Result<Unit>) -> Unit = {}) = deleteFilesImpl(files, onDone)
    fun createFolder(name: String, onDone: (Result<Unit>) -> Unit = {}) = createFolderImpl(name, onDone)
    fun createFile(name: String, onDone: (Result<Unit>) -> Unit = {}) = createFileImpl(name, onDone)
    fun chmodFile(file: File, mode: Int, onDone: (Result<Unit>) -> Unit = {}) = chmodFileImpl(file, mode, onDone)
    fun renameFile(file: File, newName: String, onDone: (Result<File>) -> Unit = {}) =
        renameFileImpl(file, newName, onDone)
    fun batchRename(items: List<BatchRenameItem>, onDone: (Result<Int>) -> Unit = {}) =
        batchRenameImpl(items, onDone)
    fun undo(onDone: (Result<Unit>) -> Unit = {}) = undoImpl(onDone)
    fun redo(onDone: (Result<Unit>) -> Unit = {}) = redoImpl(onDone)
    fun setFileModified(file: File, millis: Long, onDone: (Result<Unit>) -> Unit = {}) =
        setFileModifiedImpl(file, millis, onDone)
    fun openFile(context: Context, file: File) = openFileImpl(context, file)

    // Archive extraction & compression delegates (BrowserArchiveActions.kt)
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
    ) = startCompressImpl(context, name, format, password, encryptHeader, destDir, levelOverride, splitSizeBytes, onDone)

    fun startExtractTo(
        context: Context,
        file: File,
        destDir: File,
        password: String = "",
        relaxLimits: Boolean = false,
        onDone: (Result<Unit>, File) -> Unit = { _, _ -> }
    ) = startExtractToImpl(context, file, destDir, password, relaxLimits, onDone)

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

    override fun onCleared() {
        previewCoordinator.closePreview()
        previewCoordinator.closeVerify()
        inactiveJob?.cancel()
        BrowserPane.entries.forEach(::cancelPaneNavigation)
        undoRedo.clear()
        dismissConflictImpl()
        stopWatching()
        safVolumeController.stop()
    }
}
