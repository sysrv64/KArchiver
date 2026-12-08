@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.TextFieldValue
import com.kerneldroid.karchiver.data.IncomingUriResolver
import android.net.Uri
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import android.content.pm.ResolveInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.suggestedArchiveName
import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.presentation.components.CreateFabMenu
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.detectBarHold
import com.kerneldroid.karchiver.data.storage.AppVolume
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.os.StatFs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ExtractDest { HERE, NEW_FOLDER, CUSTOM }

private const val SCROLL_TOP_JUMP_THRESHOLD = 12
private val FabMenuEdgeInset = 16.dp

@Composable
fun BrowserScreen(
    vm: BrowserViewModel,
    confirmDelete: Boolean = true,
    autoRefresh: Boolean = false,
    equalShapes: Boolean = false,
    externalFile: File? = null,
    onExternalHandled: () -> Unit = {},
    barLifted: Boolean,
    onToggleBar: () -> Unit,
    showMenuButton: Boolean = true,
    onOpenDrawer: () -> Unit
) {
    val quoteCopyPath = LocalQuoteCopyPath.current
    val state by vm.state.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val folderSize by vm.folderSize.collectAsStateWithLifecycle()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val activeTaskCount by vm.activeTaskCount.collectAsStateWithLifecycle()
    val progressTaskId by vm.progressTaskId.collectAsStateWithLifecycle()
    val activeOp = tasks.firstOrNull { it.id == progressTaskId }
    val dialogVisible = progressTaskId != null
    val runningTask = tasks.firstOrNull { it.status == TaskStatus.RUNNING }
    val conflict by vm.conflict.collectAsStateWithLifecycle()
    val verifyActive by vm.verifyActive.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val verify by vm.verify.collectAsStateWithLifecycle()
    val volumes by vm.volumes.collectAsStateWithLifecycle()
    val grantRequest by vm.grantRequest.collectAsStateWithLifecycle()
    val defaultCompressFormat by vm.defaultCompressFormat.collectAsStateWithLifecycle()
    val searchHistory by vm.searchHistory.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var showVolumePicker by rememberSaveable { mutableStateOf(false) }
    var grantTarget by remember { mutableStateOf<AppVolume?>(null) }
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val target = grantTarget
        grantTarget = null
        if (uri != null && target != null) {
            scope.launch {
                vm.onTreeGranted(uri, target.id)
                snackbar.showSnackbar(context.getString(R.string.browser_access_granted, target.label))
            }
        }
    }

    LaunchedEffect(grantRequest) {
        val requested = grantRequest ?: return@LaunchedEffect
        val res = snackbar.showSnackbar(
            context.getString(R.string.browser_direct_access_failed, requested.label),
            actionLabel = context.getString(R.string.browser_grant_access)
        )
        if (res == SnackbarResult.ActionPerformed) {
            grantTarget = requested
            treePicker.launch(null)
        }
        vm.dismissGrantRequest()
    }

    LifecycleResumeEffect(autoRefresh, state.currentDir) {
        if (autoRefresh) vm.startWatching()
        onPauseOrDispose { vm.stopWatching() }
    }

    var searchActive by rememberSaveable { mutableStateOf(false) }
    var showSortSheet by rememberSaveable { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showOverflow by remember { mutableStateOf(false) }
    var propsFile by remember { mutableStateOf<File?>(null) }
    var renameFile by remember { mutableStateOf<File?>(null) }
    var showBatchRename by remember { mutableStateOf(false) }
    var openWithFile by remember { mutableStateOf<File?>(null) }
    var openWithApps by remember { mutableStateOf<List<ResolveInfo>>(emptyList()) }
    var pendingExtract by remember { mutableStateOf<File?>(null) }
    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by remember { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by remember { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember { mutableStateOf(false) }
    LaunchedEffect(pendingExtract) {
        extractDeleteAfter = false
    }
    var showFolderPicker by remember { mutableStateOf(false) }
    var createKind by remember { mutableStateOf<CreateKind?>(null) }
    var fabMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var fabMenuHeight by remember { mutableIntStateOf(0) }
    var fabMenuCollapsedHeight by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val pullRefreshState = rememberPullToRefreshState()
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val tabletGridState = rememberLazyGridState()
    val adaptive = rememberAdaptiveLayoutInfo()
    val showScrollTop by remember {
        derivedStateOf {
            when {
                state.viewMode == ViewMode.LIST && adaptive.isExpanded -> tabletGridState.firstVisibleItemIndex > 3
                state.viewMode == ViewMode.LIST -> listState.firstVisibleItemIndex > 3
                else -> gridState.firstVisibleItemIndex > 5
            }
        }
    }

    val selectedItems = remember(state.items, state.selected) {
        state.items.filter { state.selected.contains(it.file.absolutePath) }
    }
    val selectedSizeBytes = remember(selectedItems) {
        selectedItems.filter { !it.isDirectory }.sumOf { it.size }
    }
    val singleArchive = selectedItems.singleOrNull()?.takeIf { FormatRegistry.isArchiveFile(it.name) }

    fun openItem(item: FileItem) {
        when {
            state.isSelectionMode -> vm.toggleSelect(item.file.absolutePath)
            item.isDirectory -> vm.navigateTo(item.file)
            FormatRegistry.isArchiveFile(item.name) -> {
                vm.recordInteraction(item.file)
                pendingExtract = item.file
            }
            else -> vm.openFile(context, item.file)
        }
    }



    val handleItemClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        if (state.isSelectionMode) {
            vm.toggleSelect(item.file.absolutePath)
        } else {
            openItem(item)
        }
    }

    val handleItemLongClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        vm.toggleSelect(item.file.absolutePath)
    }

    val itemContextActions = remember(confirmDelete, state.isSelectionMode) {
        FileContextActions(
            onOpenOrExtract = { item ->
                when {
                    item.isDirectory -> vm.navigateTo(item.file)
                    FormatRegistry.isArchiveFile(item.name) -> {
                        vm.recordInteraction(item.file)
                        pendingExtract = item.file
                    }
                    else -> vm.openFile(context, item.file)
                }
            },
            onCopy = { item ->
                vm.setSelection(setOf(item.file.absolutePath))
                vm.copySelection()
            },
            onCut = { item ->
                vm.setSelection(setOf(item.file.absolutePath))
                vm.cutSelection()
            },
            onRename = { item ->
                renameFile = item.file
            },
            onCompress = { item ->
                vm.setSelection(setOf(item.file.absolutePath))
                showCompressDialog = true
            },
            onProperties = { item ->
                propsFile = item.file
            },
            onDelete = { item ->
                if (confirmDelete) {
                    vm.setSelection(setOf(item.file.absolutePath))
                    showDeleteConfirm = true
                } else {
                    vm.deleteFile(item.file) { r ->
                        scope.launch {
                            val res = snackbar.showSnackbar(
                                message = if (r.isSuccess) {
                                    context.getString(
                                        if (vm.state.value.trashEnabled) R.string.browser_moved_to_trash else R.string.browser_deleted
                                    )
                                } else {
                                    r.exceptionOrNull()?.message ?: context.getString(R.string.browser_delete_failed)
                                },
                                actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                duration = SnackbarDuration.Short
                            )
                            if (res == SnackbarResult.ActionPerformed) {
                                vm.undo()
                            }
                        }
                    }
                }
            }
        )
    }

    val handleDropUris: (List<Uri>, File, () -> Unit) -> Unit = { uris, targetDir, onComplete ->
        scope.launch {
            val copied = try {
                withContext(Dispatchers.IO) {
                    var count = 0
                    val elevated = elevationEngineFor(state.elevationMode)
                    if (!targetDir.isDirectory && elevated == null) return@withContext 0
                    val targetCanonical = runCatching { targetDir.canonicalPath }.getOrDefault(targetDir.absolutePath)
                    val incomingCacheCanonical = runCatching { File(context.cacheDir, "incoming").canonicalPath }.getOrNull()
                    for (uri in uris) {
                        val source = runCatching { IncomingUriResolver.resolve(context, uri) }.getOrNull() ?: continue
                        val sourceCanonical = runCatching { source.canonicalPath }.getOrDefault(source.absolutePath)
                        val isStagedIncoming = incomingCacheCanonical != null &&
                            sourceCanonical.startsWith(incomingCacheCanonical + File.separator)
                        try {
                            if (!source.exists()) continue
                            val parentCanonical = source.parentFile?.let { p ->
                                runCatching { p.canonicalPath }.getOrDefault(p.absolutePath)
                            }
                            if (sourceCanonical == targetCanonical ||
                                parentCanonical == targetCanonical ||
                                (source.isDirectory && targetCanonical.startsWith(sourceCanonical + File.separator))
                            ) {
                                continue
                            }
                            val result = vm.repository.copy(
                                sources = listOf(source),
                                destDir = targetDir,
                                policy = ConflictPolicy.KEEP_BOTH,
                                elevated = elevated
                            )
                            if (result.isSuccess) count++
                        } finally {
                            if (isStagedIncoming) {
                                runCatching {
                                    source.delete()
                                    source.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                                }
                            }
                        }
                    }
                    if (count > 0) {
                        MediaScanHelper.scanTree(context, targetDir)
                    }
                    count
                }
            } finally {
                onComplete()
            }
            if (copied > 0) {
                vm.refresh(silent = true)
                snackbar.showSnackbar(context.getString(R.string.browser_pasted))
            } else {
                snackbar.showSnackbar(context.getString(R.string.browser_paste_failed))
            }
        }
    }

    var showUndoRedoPill by remember { mutableStateOf(false) }
    LaunchedEffect(state.opRevision, state.canUndo, state.canRedo) {
        if (!state.canUndo && !state.canRedo) {
            showUndoRedoPill = false
        } else if (vm.consumeUndoRedoPillRevision(state.opRevision)) {
            showUndoRedoPill = true
            delay(5_500L)
            showUndoRedoPill = false
        }
    }

    fun closeSearch() {
        if (state.query.isNotBlank()) vm.recordSearchHistory(state.query)
        searchActive = false
        if (state.query.isNotEmpty()) vm.setQuery("")
    }

    BackHandler(enabled = searchActive || state.isSelectionMode || vm.canGoUp()) {
        when {
            searchActive -> closeSearch()
            state.isSelectionMode -> vm.clearSelection()
            else -> {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                vm.navigateUp()
            }
        }
    }

    RoundedTopScaffold(
        modifier = Modifier.onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when {
                event.isCtrlPressed && event.key == Key.F -> {
                    searchActive = true
                    true
                }
                event.key == Key.Escape -> {
                    when {
                        searchActive -> { closeSearch(); true }
                        state.isSelectionMode -> { vm.clearSelection(); true }
                        else -> false
                    }
                }
                event.isAltPressed && event.key == Key.DirectionLeft && vm.canGoUp() -> {
                    vm.navigateUp()
                    true
                }
                !searchActive && event.isCtrlPressed && event.key == Key.A -> {
                    vm.selectAll()
                    true
                }
                !searchActive && event.isCtrlPressed && event.key == Key.C && state.isSelectionMode -> {
                    vm.copySelection()
                    true
                }
                !searchActive && event.isCtrlPressed && event.key == Key.X && state.isSelectionMode -> {
                    vm.cutSelection()
                    true
                }
                !searchActive && event.isCtrlPressed && event.key == Key.V && vm.clipboard != null -> {
                    vm.paste { }
                    true
                }
                !searchActive && event.isCtrlPressed && event.isShiftPressed && event.key == Key.Z && state.canRedo -> {
                    vm.redo()
                    true
                }
                !searchActive && event.isCtrlPressed && !event.isShiftPressed && event.key == Key.Z && state.canUndo -> {
                    vm.undo()
                    true
                }
                else -> false
            }
        },
        barLifted = barLifted,
        snackbarHost = { DismissibleSnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
        floatingActionButton = {
            AnimatedVisibility(
                visible = !searchActive && !state.isSelectionMode && vm.clipboard == null && state.accessIssue == null,
                enter = fadeIn(KArchiverMotion.fastFade) +
                    scaleIn(initialScale = 0.8f, animationSpec = KArchiverMotion.snappyFloat) +
                    slideInVertically(KArchiverMotion.snappySpatial) { it / 3 },
                exit = fadeOut(KArchiverMotion.fastFade) +
                    scaleOut(targetScale = 0.78f, animationSpec = KArchiverMotion.snappyFloat) +
                    slideOutVertically(KArchiverMotion.snappySpatial) { it / 3 }
            ) {
                Column(
                    modifier = Modifier.navigationBarsPadding(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ScrollTopButton(
                        visible = showScrollTop && !fabMenuExpanded && fabMenuHeight <= fabMenuCollapsedHeight,
                        modifier = Modifier.padding(end = (FabMenuEdgeInset - 12.dp).coerceAtLeast(0.dp)),
                            onClick = {
                                scope.launch {
                                    when {
                                        state.viewMode == ViewMode.LIST && adaptive.isExpanded -> {
                                            if (tabletGridState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                                tabletGridState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                            }
                                            tabletGridState.animateScrollToItem(0)
                                        }
                                        state.viewMode == ViewMode.LIST -> {
                                            if (listState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                                listState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                            }
                                            listState.animateScrollToItem(0)
                                        }
                                        else -> {
                                            if (gridState.firstVisibleItemIndex > SCROLL_TOP_JUMP_THRESHOLD) {
                                                gridState.scrollToItem(SCROLL_TOP_JUMP_THRESHOLD)
                                            }
                                            gridState.animateScrollToItem(0)
                                        }
                                    }
                                }
                            }
                        )
                    CreateFabMenu(
                        expanded = fabMenuExpanded,
                        onExpandedChange = { fabMenuExpanded = it },
                        onCreateFolder = { createKind = CreateKind.FOLDER },
                        onCreateFile = { createKind = CreateKind.FILE },
                        modifier = Modifier.onSizeChanged { size ->
                            fabMenuHeight = size.height
                            if (!fabMenuExpanded && size.height < fabMenuCollapsedHeight) {
                                fabMenuCollapsedHeight = size.height
                            }
                        }
                    )
                }
            }
        },
        topBar = {
            Box(
                Modifier.detectBarHold {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onToggleBar()
                }
            ) {
            AnimatedContent(
                targetState = state.isSelectionMode,
                transitionSpec = {
                    val dir = if (targetState) -1 else 1
                    (fadeIn(KArchiverMotion.fastFade) +
                        slideInVertically(KArchiverMotion.snappySpatial) { dir * (it / 5) }) togetherWith
                        (fadeOut(KArchiverMotion.fastFade) +
                            slideOutVertically(KArchiverMotion.snappySpatial) { -dir * (it / 5) })
                },
                label = "topBarMode"
            ) { inSelection ->
            if (inSelection) {
                SelectionTopBar(
                    count = state.selected.size,
                    allSelected = state.items.isNotEmpty() && state.items.all { it.file.absolutePath in state.selected },
                    onClose = vm::clearSelection,
                    onSelectAll = vm::selectAll,
                    selectedSizeBytes = selectedSizeBytes,
                    onInvertSelection = vm::invertSelection
                )
            } else {
                SearchableTopBar(
                    searchActive = searchActive,
                    query = state.query,
                    onQueryChange = vm::setQuery,
                    onCloseSearch = ::closeSearch,
                    label = "browserSearchBar",
                    onSearch = { q -> vm.recordSearchHistory(q) }
                ) {
                Column {
                    BrowserTopBar(
                        current = state.currentDir,
                        itemCount = state.items.size,
                        canGoUp = vm.showsUpArrow(),
                        onNavigateUp = { vm.navigateUp() },
                        showMenuButton = showMenuButton,
                        onOpenDrawer = onOpenDrawer,
                        onOpenVolumes = { showVolumePicker = true },
                        showUndoRedo = showUndoRedoPill,
                        canUndo = state.canUndo,
                        canRedo = state.canRedo,
                        onUndo = {
                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                            vm.undo { r ->
                                scope.launch {
                                    val res = snackbar.showSnackbar(
                                        message = context.getString(
                                            if (r.isSuccess) R.string.browser_undone else R.string.browser_undo_failed
                                        ),
                                        actionLabel = if (r.isSuccess) context.getString(R.string.action_redo) else null,
                                        duration = SnackbarDuration.Short
                                    )
                                    if (res == SnackbarResult.ActionPerformed) {
                                        vm.redo()
                                    }
                                }
                            }
                        },
                        onRedo = {
                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                            vm.redo { r ->
                                scope.launch {
                                    snackbar.showSnackbar(
                                        context.getString(
                                            if (r.isSuccess) R.string.browser_redone else R.string.browser_redo_failed
                                        )
                                    )
                                }
                            }
                        },
                        onToggleSearch = { searchActive = true },
                        onOpenSort = { showSortSheet = true },
                        showProgress = activeTaskCount > 0 && !dialogVisible,
                        progressFraction = runningTask?.fraction ?: 0f,
                        progressDeterminate = (runningTask?.total ?: 0L) > 0L,
                        onShowProgress = vm::showProgressDialog
                    )
                    val currentPath = state.currentDir.absolutePath
                    val isCurrentFavorite = currentPath in state.favorites
                    Breadcrumbs(
                        current = state.currentDir,
                        volumes = volumes,
                        systemBrowsing = vm.canBrowseSystem(),
                        isFavorite = isCurrentFavorite,
                        onToggleFavorite = {
                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                            scope.launch {
                                val added = vm.toggleFavorite(currentPath)
                                snackbar.showSnackbar(
                                    context.getString(
                                        if (added) R.string.browser_added_favorites else R.string.browser_removed_favorites
                                    )
                                )
                            }
                        },
                        onNavigate = vm::navigateTo,
                        onOpenVolumes = { showVolumePicker = true }
                    )
                    }
                }
            }
            }
            }
        },
    ) { padding ->
        val showSearchChips = searchActive && state.query.isBlank() && searchHistory.isNotEmpty()
        LaunchedEffect(showSearchChips) {
            if (showSearchChips) {
                when {
                    state.viewMode == ViewMode.LIST && adaptive.isExpanded ->
                        if (tabletGridState.firstVisibleItemIndex <= 1) tabletGridState.scrollToItem(0)
                    state.viewMode == ViewMode.LIST ->
                        if (listState.firstVisibleItemIndex <= 1) listState.scrollToItem(0)
                    else ->
                        if (gridState.firstVisibleItemIndex <= 1) gridState.scrollToItem(0)
                }
            }
        }
        val searchChipsHeader: (@Composable () -> Unit)? = if (showSearchChips) {
            {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    searchHistory.forEach { recentQuery ->
                        SuggestionChip(
                            onClick = {
                                vm.setQuery(recentQuery)
                                vm.recordSearchHistory(recentQuery)
                            },
                            label = {
                                Text(
                                    recentQuery,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            icon = { Icon(AppSymbols.History, null, Modifier.size(16.dp)) }
                        )
                    }
                    AssistChip(
                        onClick = { vm.clearSearchHistory() },
                        label = { Text(stringResource(R.string.browser_search_history_clear)) },
                        leadingIcon = { Icon(AppSymbols.Close, null, Modifier.size(16.dp)) }
                    )
                }
            }
        } else {
            null
        }
        Column(Modifier.fillMaxSize().padding(padding)) {
            var showLoadingUi by remember { mutableStateOf(false) }
            LaunchedEffect(state.isLoading) {
                if (state.isLoading) {
                    delay(140L)
                    showLoadingUi = true
                } else {
                    showLoadingUi = false
                }
            }
            if (showLoadingUi) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp))
            }
            if (state.searchDeep && state.query.isNotBlank()) {
                Text(
                    text = if (state.searchCapped) {
                        pluralStringResource(R.plurals.browser_scanned_files_limit, state.searchScanned, state.searchScanned)
                    } else {
                        pluralStringResource(R.plurals.browser_scanned_files, state.searchScanned, state.searchScanned)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        vm.refresh(pullToRefresh = true)
                    },
                    state = pullRefreshState,
                    modifier = Modifier.fillMaxSize(),
                    indicator = {}
                ) {
                    Box(Modifier.fillMaxSize()) {
                        val upAction: (() -> Unit)? = if (vm.canGoUp()) {
                            { vm.navigateUp() }
                        } else {
                            null
                        }
                        val accessIssue = state.accessIssue
                        when {
                            showLoadingUi && state.items.isEmpty() -> CenterLoading()
                            state.items.isEmpty() && upAction == null && accessIssue != null ->
                                AccessBlockedState(issue = accessIssue)
                            state.items.isEmpty() && upAction == null -> EmptyState(query = state.query)
                            state.viewMode == ViewMode.LIST -> FileList(
                                state = state,
                                listState = listState,
                                onItemClick = handleItemClick,
                                onItemLongClick = handleItemLongClick,
                                onNavigateUp = upAction,
                                equalShapes = equalShapes,
                                onSelectionChange = vm::setSelection,
                                tabletGridState = tabletGridState,
                                headerContent = searchChipsHeader,
                                contextActions = itemContextActions,
                                onDropUris = handleDropUris
                            )
                            else -> FileGrid(
                                state = state,
                                gridState = gridState,
                                onItemClick = handleItemClick,
                                onItemLongClick = handleItemLongClick,
                                onNavigateUp = upAction,
                                equalShapes = equalShapes,
                                onSelectionChange = vm::setSelection,
                                headerContent = searchChipsHeader,
                                contextActions = itemContextActions,
                                onDropUris = handleDropUris
                            )
                        }
                    }
                }
                val showPullInfo = pullRefreshState.distanceFraction > 0.08f || refreshing
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                ) {
                    AnimatedVisibility(
                        visible = showPullInfo,
                        enter = fadeIn(KArchiverMotion.fastFade) +
                            expandVertically(
                                animationSpec = KArchiverMotion.snappySize,
                                expandFrom = Alignment.Top
                            ) +
                            scaleIn(initialScale = 0.96f, animationSpec = KArchiverMotion.snappyFloat),
                        exit = fadeOut(KArchiverMotion.fastFade) +
                            shrinkVertically(
                                animationSpec = KArchiverMotion.snappySize,
                                shrinkTowards = Alignment.Top
                            )
                    ) {
                        val matchingSize = folderSize.path == state.currentDir.absolutePath
                        FolderPullInfoCard(
                            currentDir = state.currentDir,
                            items = state.items,
                            folderSizeBytes = if (matchingSize) folderSize.bytes else null,
                            isCalculatingSize = !matchingSize || folderSize.isCalculating,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
                        )
                    }
                    PullToRefreshDefaults.LoadingIndicator(
                        state = pullRefreshState,
                        isRefreshing = refreshing,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                SelectionBottomBar(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .navigationBarsPadding()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    visible = state.isSelectionMode,
                    canExtract = singleArchive != null,
                    onCopy = {
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        vm.copySelection()
                    },
                    onCut = {
                        haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        vm.cutSelection()
                    },
                    onDelete = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (confirmDelete) showDeleteConfirm = true
                        else vm.deleteSelection { r ->
                            scope.launch {
                                val res = snackbar.showSnackbar(
                                    message = if (r.isSuccess) {
                                        context.getString(
                                            if (vm.state.value.trashEnabled) R.string.browser_moved_to_trash else R.string.browser_deleted
                                        )
                                    } else {
                                        r.exceptionOrNull()?.message ?: context.getString(R.string.browser_delete_failed)
                                    },
                                    actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                    duration = SnackbarDuration.Short
                                )
                                if (res == SnackbarResult.ActionPerformed) {
                                    vm.undo()
                                }
                            }
                        }
                    },
                    onCompress = { showCompressDialog = true },
                    onExtract = {
                        pendingExtract = singleArchive?.file
                    },
                    onOpenOverflow = { showOverflow = true },
                    overflowContent = {
                        val files = selectedItems.map { it.file }
                        val single = files.singleOrNull()
                        val selectedPaths = files.map { it.absolutePath }
                        val favCount = selectedPaths.count { it in state.favorites }
                        val favState = when {
                            selectedPaths.isEmpty() -> null
                            favCount == 0 -> FavoriteSelectionState.NONE
                            favCount == selectedPaths.size -> FavoriteSelectionState.ALL
                            else -> FavoriteSelectionState.MIXED
                        }
                        FileOverflowMenu(
                            expanded = showOverflow,
                            onDismiss = { showOverflow = false },
                            single = single != null,
                            favoriteState = favState,
                            onAddFavorites = {
                                vm.clearSelection()
                                scope.launch {
                                    vm.addFavorites(selectedPaths)
                                    snackbar.showSnackbar(context.getString(R.string.browser_added_favorites))
                                }
                            },
                            onRemoveFavorites = {
                                vm.clearSelection()
                                scope.launch {
                                    vm.removeFavorites(selectedPaths)
                                    snackbar.showSnackbar(context.getString(R.string.browser_removed_favorites))
                                }
                            },
                            onInvertFavorites = {
                                vm.clearSelection()
                                scope.launch {
                                    vm.invertFavorites(selectedPaths)
                                    snackbar.showSnackbar(context.getString(R.string.browser_favorites_updated))
                                }
                            },
                            onRename = if (single != null) { { renameFile = single } } else null,
                            onBatchRename = if (files.size > 1) { { showBatchRename = true } } else null,
                            onProperties = { if (single != null) propsFile = single },
                            onShare = {
                                shareFiles(context, files).onFailure {
                                    scope.launch { snackbar.showSnackbar(context.getString(R.string.browser_cannot_share)) }
                                }
                            },
                            onOpenWith = {
                                if (single != null) {
                                    scope.launch {
                                        val mime = if (single.isDirectory) "*/*"
                                        else FormatRegistry.forExtension(single.extension).mime
                                        openWithApps = queryOpenWith(context, single, mime)
                                        openWithFile = single
                                    }
                                }
                            },
                            onCopyPath = {
                                copyPaths(context, files, quoteCopyPath)
                                scope.launch {
                                    snackbar.showSnackbar(
                                        context.getString(
                                            if (files.size == 1) R.string.browser_path_copied else R.string.browser_paths_copied
                                        )
                                    )
                                }
                            }
                        )
                    }
                )
                ClipboardFloatingBar(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .navigationBarsPadding()
                        .padding(start = 16.dp, bottom = 16.dp),
                    visible = !state.isSelectionMode && vm.clipboard != null,
                    count = vm.clipboard?.first?.size ?: 0,
                    onPaste = {
                        vm.paste { r ->
                            scope.launch {
                                val res = snackbar.showSnackbar(
                                    message = context.getString(if (r.isSuccess) R.string.browser_pasted else R.string.browser_paste_failed),
                                    actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                    duration = SnackbarDuration.Short
                                )
                                if (res == SnackbarResult.ActionPerformed) {
                                    vm.undo()
                                }
                            }
                        }
                    },
                    onCancel = vm::cancelClipboard
                )
            }
        }
    }

    if (showSortSheet) {
        SortSheet(state = state, vm = vm, onDismiss = { showSortSheet = false })
    }

    if (showVolumePicker) {
        VolumePickerDialog(
            current = state.currentDir,
            volumes = volumes,
            onPick = { vm.switchVolume(it); showVolumePicker = false },
            onDismiss = { showVolumePicker = false }
        )
    }

    propsFile?.let { file ->
        val target = remember(file, state.elevationMode) {
            FilePropertiesTarget(
                file = file,
                repo = vm.repository,
                elevated = state.elevationMode != "off",
                elevatedFs = com.kerneldroid.karchiver.data.elevation.elevationEngineFor(state.elevationMode),
                onRenameRequest = { newName, onDone ->
                    vm.renameFile(file, newName) { r ->
                        scope.launch {
                            snackbar.showSnackbar(
                                if (r.isSuccess) context.getString(R.string.browser_renamed_to, r.getOrNull()?.name ?: newName)
                                else context.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_renamed, R.string.browser_could_not_rename)
                                )
                            )
                        }
                        if (r.isSuccess) propsFile = null
                        onDone(r.map { })
                    }
                },
                onSetModifiedRequest = { millis, onDone -> vm.setFileModified(file, millis, onDone) },
                onChmodRequest = { mode, onDone -> vm.chmodFile(file, mode, onDone) },
            )
        }
        PropertiesSheet(target = target, onDismiss = { propsFile = null })
    }

    renameFile?.let { file ->
        var draft by remember(file.absolutePath) {
            mutableStateOf(
                TextFieldValue(
                    text = file.name,
                    selection = initialRenameSelection(file.name, file.isDirectory)
                )
            )
        }
        val focusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
        AlertDialog(
            onDismissRequest = { renameFile = null },
            icon = { Icon(AppSymbols.Edit, null) },
            title = { Text(stringResource(R.string.action_rename)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(stringResource(R.string.word_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester)
                )
            },
            confirmButton = {
                TextButton(
                    enabled = draft.text.isNotBlank() && draft.text.trim() != file.name,
                    onClick = {
                        val newName = draft.text.trim()
                        renameFile = null
                        vm.clearSelection()
                        vm.renameFile(file, newName) { r ->
                            scope.launch {
                                snackbar.showSnackbar(
                                    if (r.isSuccess) context.getString(R.string.browser_renamed_to, r.getOrNull()?.name ?: newName)
                                    else context.getString(
                                        vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_renamed, R.string.browser_could_not_rename)
                                    )
                                )
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { renameFile = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showBatchRename && selectedItems.size > 1) {
        val visibleNames = remember(state.items) { state.items.map { it.name }.toSet() }
        val existingNames by produceState(
            initialValue = visibleNames,
            state.currentDir.absolutePath,
            state.elevationMode,
            visibleNames
        ) {
            val fullNames = withContext(Dispatchers.IO) {
                vm.repository.listNames(state.currentDir, elevationEngineFor(state.elevationMode))
            }
            value = if (fullNames.isNotEmpty()) fullNames + visibleNames else visibleNames
        }
        BatchRenameDialog(
            items = selectedItems,
            existingNames = existingNames,
            onApply = { planned ->
                showBatchRename = false
                vm.batchRename(planned) { r ->
                    scope.launch {
                        snackbar.showSnackbar(
                            r.fold(
                                onSuccess = { count ->
                                    context.resources.getQuantityString(R.plurals.browser_batch_renamed_count, count, count)
                                },
                                onFailure = {
                                    context.getString(R.string.browser_could_not_rename)
                                }
                            )
                        )
                    }
                }
            },
            onDismiss = { showBatchRename = false }
        )
    }

    val openWithTarget = openWithFile
    if (openWithTarget != null) {
        OpenWithDialog(
            apps = openWithApps,
            packageManager = context.packageManager,
            onDismiss = { openWithFile = null },
            onPick = { app ->
                val mime = if (openWithTarget.isDirectory) "*/*"
                else FormatRegistry.forExtension(openWithTarget.extension).mime
                launchOpenWith(context, openWithTarget, mime, app).onFailure {
                    scope.launch { snackbar.showSnackbar(context.getString(R.string.browser_cannot_open_with)) }
                }
                openWithFile = null
            }
        )
    }

    if (conflict != null) {
        val request = conflict!!
        val itemCount = request.names.size
        AlertDialog(
            onDismissRequest = { vm.dismissConflict() },
            icon = { Icon(AppSymbols.ContentCopy, null) },
            title = {
                Text(pluralStringResource(R.plurals.browser_conflict_items_exist, itemCount, itemCount))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.browser_destination_contains),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    request.names.take(5).forEach { name ->
                        Text(
                            text = stringResource(R.string.browser_bullet_item, name),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (itemCount > 5) {
                        Text(
                            text = pluralStringResource(R.plurals.browser_and_more, itemCount - 5, itemCount - 5),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.SKIP) }) {
                        Text(stringResource(R.string.word_skip))
                    }
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.KEEP_BOTH) }) {
                        Text(stringResource(R.string.word_keep_both))
                    }
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.REPLACE) }) {
                        Text(stringResource(R.string.word_replace))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissConflict() }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showDeleteConfirm) {
        val count = state.selected.size
        val trash = state.trashEnabled
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = {
                Text(
                    if (trash) {
                        pluralStringResource(R.plurals.browser_move_to_trash_title, count, count)
                    } else {
                        pluralStringResource(R.plurals.browser_delete_title, count, count)
                    }
                )
            },
            text = {
                Text(
                    stringResource(
                        if (trash) R.string.browser_trash_restore_hint else R.string.browser_delete_irreversible
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    vm.deleteSelection { r ->
                        scope.launch {
                            val res = snackbar.showSnackbar(
                                message = if (r.isSuccess) {
                                    context.getString(if (trash) R.string.browser_moved_to_trash else R.string.browser_deleted)
                                } else {
                                    r.exceptionOrNull()?.message ?: context.getString(R.string.browser_delete_failed)
                                },
                                actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                duration = SnackbarDuration.Short
                            )
                            if (res == SnackbarResult.ActionPerformed) {
                                vm.undo()
                            }
                        }
                    }
                }) { Text(stringResource(if (trash) R.string.action_move else R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showCompressDialog) {
        val defaultArchiveBase = stringResource(R.string.browser_default_archive_base)
        val initialArchiveName = remember(selectedItems, defaultCompressFormat, defaultArchiveBase) {
            suggestedArchiveName(selectedItems.map { it.name }, defaultCompressFormat, defaultArchiveBase)
        }
        var name by rememberSaveable(initialArchiveName) { mutableStateOf(initialArchiveName) }
        val compressionPassword = remember { TextFieldState() }
        var format by remember { mutableStateOf(defaultCompressFormat) }
        var encryptFileList by remember { mutableStateOf(true) }
        val hasPassword by remember { derivedStateOf { format.supportsPassword && compressionPassword.text.isNotEmpty() } }
        LaunchedEffect(format) {
            if (!format.supportsPassword && compressionPassword.text.isNotEmpty()) {
                compressionPassword.edit { replace(0, length, "") }
            }
        }
        LaunchedEffect(hasPassword) {
            if (!hasPassword) encryptFileList = true
        }
        val encryptHeader = format == CompressFormat.SEVEN_Z && hasPassword && encryptFileList
        var compressDestDir by remember(state.currentDir.absolutePath) { mutableStateOf(state.currentDir) }
        var showCompressFolderPicker by remember { mutableStateOf(false) }
        var selectedLevel by remember(format) { mutableIntStateOf(vm.defaultCompressionLevelFor(format)) }
        var splitSizeBytes by remember { mutableStateOf(0L) }
        val formatScroll = rememberScrollState()
        val levelScroll = rememberScrollState()
        val splitScroll = rememberScrollState()
        val finalName = normalizeArchiveName(name.ifBlank { defaultArchiveBase }, format)
        val spaceCheck by produceState<Pair<Long, Long>?>(initialValue = null, selectedItems, compressDestDir.absolutePath) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val needed = selectedItems.sumOf { item ->
                        if (item.isDirectory) {
                            safeDirSizeBytes(item.file)
                        } else {
                            item.size
                        }
                    }
                    val stat = StatFs(compressDestDir.absolutePath)
                    needed to stat.availableBytes
                }.getOrNull()
            }
        }
        val levelSpec = CompressionLevels.spec(format)
        AlertDialog(
            modifier = Modifier.imePadding(),
            properties = DialogProperties(decorFitsSystemWindows = false),
            onDismissRequest = { showCompressDialog = false },
            icon = { Icon(AppSymbols.Archive, null) },
            title = { Text(stringResource(R.string.browser_compress_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(formatScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompressFormat.entries.forEach { entry ->
                            FilterChip(
                                selected = format == entry,
                                onClick = {
                                    format = entry
                                    name = normalizeArchiveName(name.ifBlank { defaultArchiveBase }, entry)
                                    if (entry != CompressFormat.ZIP) splitSizeBytes = 0L
                                },
                                label = { Text(entry.label) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.browser_archive_name)) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { showCompressFolderPicker = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                AppSymbols.FolderOpen,
                                null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.browser_destination),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Text(
                                    compressDestDir.absolutePath,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                AppSymbols.ChevronRight,
                                null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (levelSpec != null) {
                        val fastLevel = if (levelSpec.zeroMeansStore) maxOf(levelSpec.min, 1) else levelSpec.min
                        val levelPresets = buildList {
                            if (levelSpec.zeroMeansStore) {
                                add(0 to R.string.browser_compress_level_store)
                            }
                            add(fastLevel to R.string.browser_compress_level_fast)
                            add(levelSpec.default to R.string.browser_compress_level_normal)
                            add(levelSpec.max to R.string.browser_compress_level_best)
                        }.distinctBy { it.first }
                        val configuredLevel = remember(format) { vm.defaultCompressionLevelFor(format) }
                        val presetLevels = remember(levelPresets) { levelPresets.map { it.first }.toSet() }
                        val customLevel = configuredLevel.takeIf { it !in presetLevels }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.browser_compress_level_label),
                                style = MaterialTheme.typography.labelMedium
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(levelScroll),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                levelPresets.forEach { (lvl, labelRes) ->
                                    FilterChip(
                                        selected = selectedLevel == lvl,
                                        onClick = { selectedLevel = lvl },
                                        label = { Text(stringResource(labelRes)) }
                                    )
                                }
                                if (customLevel != null) {
                                    val customLabel = stringResource(R.string.settings_palette_custom)
                                    FilterChip(
                                        selected = selectedLevel == customLevel,
                                        onClick = { selectedLevel = customLevel },
                                        label = { Text("$customLabel ($customLevel)") }
                                    )
                                }
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = format == CompressFormat.ZIP,
                        enter = fadeIn(KArchiverMotion.fastFade) + expandVertically(KArchiverMotion.snappySize),
                        exit = fadeOut(KArchiverMotion.fastFade) + shrinkVertically(KArchiverMotion.snappySize)
                    ) {
                        val splitOptions = listOf(
                            0L to R.string.browser_split_off,
                            10L * 1024L * 1024L to R.string.browser_split_10mb,
                            50L * 1024L * 1024L to R.string.browser_split_50mb,
                            100L * 1024L * 1024L to R.string.browser_split_100mb,
                            500L * 1024L * 1024L to R.string.browser_split_500mb
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.browser_split_zip_label),
                                style = MaterialTheme.typography.labelMedium
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(splitScroll),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                splitOptions.forEach { (bytes, labelRes) ->
                                    FilterChip(
                                        selected = splitSizeBytes == bytes,
                                        onClick = { splitSizeBytes = bytes },
                                        label = { Text(stringResource(labelRes)) }
                                    )
                                }
                            }
                        }
                    }
                    spaceCheck?.let { (neededBytes, freeBytes) ->
                        if (neededBytes > freeBytes && freeBytes >= 0L) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(AppSymbols.Warning, null, Modifier.size(18.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.browser_low_space_warning,
                                            formatBytes(neededBytes),
                                            formatBytes(freeBytes)
                                        ),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                    if (format.supportsPassword) {
                        CompressionPasswordField(
                            state = compressionPassword,
                            label = stringResource(R.string.browser_password_optional)
                        )
                        if (format == CompressFormat.SEVEN_Z) {
                            EncryptFileListOption(
                                checked = encryptHeader,
                                enabled = hasPassword,
                                onCheckedChange = {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    encryptFileList = it
                                }
                            )
                        }
                        Text(
                            stringResource(R.string.browser_password_aes_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            stringResource(R.string.browser_password_unsupported, format.label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        stringResource(R.string.browser_will_be_created, "${compressDestDir.absolutePath}/$finalName"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val chosenName = finalName
                    val chosenFormat = format
                    val chosenPassword = if (chosenFormat.supportsPassword) compressionPassword.text.toString() else ""
                    val chosenEncryptHeader = encryptHeader
                    val chosenDestDir = compressDestDir
                    val chosenLevel = if (levelSpec != null) selectedLevel else null
                    val chosenSplit = if (chosenFormat == CompressFormat.ZIP) splitSizeBytes else 0L
                    showCompressDialog = false
                    vm.startCompress(
                        context = context,
                        name = chosenName,
                        format = chosenFormat,
                        password = chosenPassword,
                        encryptHeader = chosenEncryptHeader,
                        destDir = chosenDestDir,
                        levelOverride = chosenLevel,
                        splitSizeBytes = chosenSplit
                    ) { r ->
                        scope.launch {
                            snackbar.showSnackbar(
                                context.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_archive_created, R.string.browser_compression_failed)
                                )
                            )
                        }
                    }
                }) { Text(stringResource(R.string.action_compress)) }
            },
            dismissButton = { TextButton(onClick = { showCompressDialog = false }) { Text(stringResource(R.string.action_cancel)) } }
        )
        if (showCompressFolderPicker) {
            FolderPickerDialog(
                startDir = compressDestDir,
                vm = vm,
                onPick = {
                    compressDestDir = it
                    showCompressFolderPicker = false
                },
                onDismiss = { showCompressFolderPicker = false }
            )
        }
    }

    fun cleanupEmptyExtractDir(dir: File, isNewFolder: Boolean) {
        if (!isNewFolder) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (dir.isDirectory && dir.listFiles()?.isEmpty() == true) {
                    dir.delete()
                }
            }
        }
    }

    fun deleteArchiveWithSplitVolumes(target: File) {
        scope.launch {
            val inCache = withContext(Dispatchers.IO) { isInsideCacheDir(context, target) }
            if (inCache) return@launch
            val volumes = withContext(Dispatchers.IO) { collectSplitArchiveVolumes(target) }
            if (volumes.isNotEmpty()) {
                vm.deleteFiles(volumes)
            }
        }
    }

    pendingExtract?.let { file ->
        var password by remember(file.absolutePath) { mutableStateOf("") }
        val isTempCacheCopy by produceState(
            initialValue = isInsideCacheDirFast(context, file),
            file.absolutePath
        ) {
            value = withContext(Dispatchers.IO) { isInsideCacheDir(context, file) }
        }
        val extractBaseDir by produceState(
            initialValue = safeExtractBaseDirFast(context, file, state.currentDir),
            file.absolutePath,
            state.currentDir.absolutePath
        ) {
            value = withContext(Dispatchers.IO) { safeExtractBaseDir(context, file, state.currentDir) }
        }
        val newFolder = remember(extractBaseDir.absolutePath, file.name) {
            File(extractBaseDir, nameWithoutArchiveExtension(file.name))
        }
        AlertDialog(
            onDismissRequest = { pendingExtract = null },
            icon = { Icon(AppSymbols.FolderOpen, null) },
            title = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(stringResource(R.string.browser_destination), style = MaterialTheme.typography.labelLarge)
                    ExtractDestRow(
                        selected = extractDest == ExtractDest.HERE,
                        title = stringResource(R.string.browser_extract_here),
                        subtitle = extractBaseDir.absolutePath,
                        onSelect = { extractDest = ExtractDest.HERE }
                    )
                    ExtractDestRow(
                        selected = extractDest == ExtractDest.NEW_FOLDER,
                        title = stringResource(R.string.browser_new_folder),
                        subtitle = newFolder.absolutePath,
                        onSelect = { extractDest = ExtractDest.NEW_FOLDER }
                    )
                    ExtractDestRow(
                        selected = extractDest == ExtractDest.CUSTOM,
                        title = stringResource(R.string.browser_choose_folder),
                        subtitle = extractCustomDir?.absolutePath ?: stringResource(R.string.browser_tap_to_pick_folder),
                        onSelect = {
                            extractDest = ExtractDest.CUSTOM
                            showFolderPicker = true
                        }
                    )
                    if (!isTempCacheCopy) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    extractDeleteAfter = !extractDeleteAfter
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = extractDeleteAfter, onCheckedChange = { extractDeleteAfter = it })
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.browser_delete_after_extraction))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    PasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = stringResource(R.string.browser_password_if_required)
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = extractDest != ExtractDest.CUSTOM || extractCustomDir != null,
                    onClick = {
                        val chosenPassword = password
                        val dest = when (extractDest) {
                            ExtractDest.HERE -> extractBaseDir
                            ExtractDest.NEW_FOLDER -> newFolder
                            ExtractDest.CUSTOM -> extractCustomDir
                        } ?: return@Button
                        val isNewFolder = extractDest == ExtractDest.NEW_FOLDER
                        val deleteAfter = if (isTempCacheCopy) false else extractDeleteAfter
                        pendingExtract = null
                        vm.startExtractTo(context, file, dest, chosenPassword) { r, resolvedDest ->
                            val effectiveNewFolder = isNewFolder || resolvedDest.absolutePath != dest.absolutePath
                            val err = r.exceptionOrNull()
                            val pwKind = classifyPasswordError(err)
                            if (pwKind != PasswordErrorKind.NONE) {
                                cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                                val errRes = if (pwKind == PasswordErrorKind.WRONG) {
                                    R.string.browser_wrong_password
                                } else {
                                    R.string.browser_password_required
                                }
                                extractPasswordRetry = ExtractPasswordRetry(file, resolvedDest, effectiveNewFolder, deleteAfter, errRes)
                            } else if (isResourceLimitError(err)) {
                                cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                                extractLimitRetry = ExtractLimitRetry(
                                    file = file,
                                    dest = resolvedDest,
                                    password = chosenPassword,
                                    isNewFolder = effectiveNewFolder,
                                    deleteAfter = deleteAfter,
                                    reason = err?.message.orEmpty()
                                )
                            } else {
                                if (r.isFailure) {
                                    cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                                }
                                if (r.isSuccess && deleteAfter) {
                                    deleteArchiveWithSplitVolumes(file)
                                }
                                scope.launch {
                                    snackbar.showSnackbar(
                                        context.getString(
                                            vm.archiveOpMessage(err, R.string.browser_extracted, R.string.browser_extraction_failed)
                                        )
                                    )
                                }
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_extract)) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        pendingExtract = null
                        vm.openPreview(file)
                    }) { Text(stringResource(R.string.browser_preview)) }
                    TextButton(onClick = {
                        pendingExtract = null
                        vm.verifyArchive(file)
                    }) { Text(stringResource(R.string.browser_verify)) }
                    TextButton(onClick = { pendingExtract = null }) { Text(stringResource(R.string.action_cancel)) }
                }
            }
        )
    }

    extractPasswordRetry?.let { retry ->
        var retryPassword by remember(retry) { mutableStateOf("") }
        val isWrong = retry.errorRes == R.string.browser_wrong_password
        fun launchRetry() {
            val entered = retryPassword
            retryPassword = ""
            extractPasswordRetry = null
            vm.startExtractTo(context, retry.file, retry.dest, entered) { r, resolvedDest ->
                val effectiveNewFolder = retry.isNewFolder || resolvedDest.absolutePath != retry.dest.absolutePath
                val err = r.exceptionOrNull()
                val pwKind = classifyPasswordError(err)
                if (pwKind != PasswordErrorKind.NONE) {
                    cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                    val errRes = if (pwKind == PasswordErrorKind.WRONG) {
                        R.string.browser_wrong_password
                    } else {
                        R.string.browser_password_required
                    }
                    extractPasswordRetry = retry.copy(dest = resolvedDest, isNewFolder = effectiveNewFolder, errorRes = errRes)
                } else if (isResourceLimitError(err)) {
                    cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                    extractLimitRetry = ExtractLimitRetry(
                        file = retry.file,
                        dest = resolvedDest,
                        password = entered,
                        isNewFolder = effectiveNewFolder,
                        deleteAfter = retry.deleteAfter,
                        reason = err?.message.orEmpty()
                    )
                } else {
                    if (r.isFailure) {
                        cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                    }
                    if (r.isSuccess && retry.deleteAfter) {
                        deleteArchiveWithSplitVolumes(retry.file)
                    }
                    scope.launch {
                        snackbar.showSnackbar(
                            context.getString(
                                vm.archiveOpMessage(err, R.string.browser_extracted, R.string.browser_extraction_failed)
                            )
                        )
                    }
                }
            }
        }
        AlertDialog(
            onDismissRequest = { extractPasswordRetry = null },
            icon = { Icon(AppSymbols.Lock, null) },
            title = { Text(retry.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(retry.errorRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isWrong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PasswordField(
                        value = retryPassword,
                        onValueChange = { retryPassword = it },
                        label = stringResource(R.string.word_password),
                        isError = isWrong,
                        onDone = { if (retryPassword.isNotEmpty()) launchRetry() }
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = retryPassword.isNotEmpty(),
                    onClick = ::launchRetry
                ) { Text(stringResource(R.string.action_extract)) }
            },
            dismissButton = {
                TextButton(onClick = { extractPasswordRetry = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    extractLimitRetry?.let { retry ->
        AlertDialog(
            onDismissRequest = {
                cleanupEmptyExtractDir(retry.dest, retry.isNewFolder)
                extractLimitRetry = null
            },
            icon = { Icon(AppSymbols.Warning, null) },
            title = { Text(stringResource(R.string.browser_extract_limit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.browser_extract_limit_message),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (retry.reason.isNotBlank()) {
                        Text(
                            text = retry.reason,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = stringResource(R.string.browser_extract_limit_protections_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val req = retry
                    extractLimitRetry = null
                    vm.startExtractTo(context, req.file, req.dest, req.password, relaxLimits = true) { r, resolvedDest ->
                        val effectiveNewFolder = req.isNewFolder || resolvedDest.absolutePath != req.dest.absolutePath
                        if (r.isFailure) {
                            cleanupEmptyExtractDir(resolvedDest, effectiveNewFolder)
                        }
                        if (r.isSuccess && req.deleteAfter) {
                            deleteArchiveWithSplitVolumes(req.file)
                        }
                        scope.launch {
                            snackbar.showSnackbar(
                                context.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_extracted, R.string.browser_extraction_failed)
                                )
                            )
                        }
                    }
                }) { Text(stringResource(R.string.browser_extract_limit_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    cleanupEmptyExtractDir(retry.dest, retry.isNewFolder)
                    extractLimitRetry = null
                }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showFolderPicker) {
        FolderPickerDialog(
            startDir = extractCustomDir ?: pendingExtract?.let { safeExtractBaseDirFast(context, it, state.currentDir) } ?: state.currentDir,
            vm = vm,
            onPick = {
                extractCustomDir = it
                extractDest = ExtractDest.CUSTOM
                showFolderPicker = false
            },
            onDismiss = { showFolderPicker = false }
        )
    }

    externalFile?.let { file ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = onExternalHandled, sheetState = sheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    file.parentFile?.absolutePath ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(8.dp))
                if (FormatRegistry.isArchiveFile(file.name)) {
                    SheetActionRow(AppSymbols.Visibility, stringResource(R.string.browser_preview)) {
                        onExternalHandled()
                        vm.openPreview(file)
                    }
                    SheetActionRow(AppSymbols.FolderOpen, stringResource(R.string.action_extract)) {
                        pendingExtract = file
                        onExternalHandled()
                    }
                    SheetActionRow(AppSymbols.Verified, stringResource(R.string.browser_verify)) {
                        onExternalHandled()
                        vm.verifyArchive(file)
                    }
                }
                SheetActionRow(AppSymbols.OpenInNew, stringResource(R.string.action_open_with)) {
                    scope.launch {
                        val mime = FormatRegistry.forExtension(file.extension).mime
                        openWithApps = queryOpenWith(context, file, mime)
                        openWithFile = file
                    }
                    onExternalHandled()
                }
                SheetActionRow(AppSymbols.Share, stringResource(R.string.action_share)) {
                    shareFiles(context, listOf(file))
                    onExternalHandled()
                }
                SheetActionRow(AppSymbols.Info, stringResource(R.string.action_properties)) {
                    propsFile = file
                    onExternalHandled()
                }
                SheetActionRow(AppSymbols.ContentCopy, stringResource(R.string.browser_copy_path)) {
                    copyPaths(context, listOf(file), quoteCopyPath)
                    onExternalHandled()
                }
            }
        }
    }

    preview.file?.let { file ->
        PreviewSheet(
            archive = file,
            preview = preview,
            viewMode = state.viewMode,
            elevationMode = state.elevationMode,
            barLifted = barLifted,
            fallbackExtractDir = state.currentDir,
            onDismiss = vm::closePreview,
            onExitToFolder = { vm.closePreview(); vm.navigateTo(it) },
            onUnlock = { password -> vm.openPreview(file, password) }
        )
    }

    LaunchedEffect(preview.error) {
        val err = preview.error
        if (preview.file != null && err != null &&
            err != R.string.browser_password_required && err != R.string.browser_wrong_password
        ) {
            snackbar.showSnackbar(context.getString(err))
        }
    }

    val verifyFile = verify.file
    val verifyReport = verify.report
    val verifyError = verify.error
    if (verifyFile != null && !verify.isLoading && (verifyReport != null || verifyError != null)) {
        var verifyPassword by remember(verifyFile.absolutePath, verify.passwordUsed) { mutableStateOf("") }
        val needsVerifyPassword = (verifyReport?.passwordRequired == true) ||
            verifyError == R.string.browser_password_required || verifyError == R.string.browser_wrong_password
        AlertDialog(
            onDismissRequest = vm::closeVerify,
            icon = {
                Icon(
                    if (verifyReport != null && verifyReport.ok) AppSymbols.Verified else AppSymbols.ErrorOutline,
                    null
                )
            },
            title = { Text(verifyFile.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                when {
                    verifyError != null && !needsVerifyPassword -> Text(stringResource(verifyError))
                    verifyReport == null && !needsVerifyPassword -> Text(stringResource(R.string.browser_verification_failed))
                    verifyReport != null && !verifyReport.passwordRequired && verifyReport.ok ->
                        Text(pluralStringResource(R.plurals.browser_archive_ok, verifyReport.entries, verifyReport.entries))
                    verifyReport != null && !verifyReport.passwordRequired -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.browser_archive_damaged, verifyReport.failures.size, verifyReport.entries))
                            verifyReport.failures.take(5).forEach { failure ->
                                Text(
                                    stringResource(R.string.browser_failure_line, failure.name, failure.reason),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (verifyReport.failures.size > 5) {
                                Text(
                                    pluralStringResource(
                                        R.plurals.browser_and_more_failures,
                                        verifyReport.failures.size - 5,
                                        verifyReport.failures.size - 5
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = stringResource(verifyError ?: R.string.browser_password_required),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (verifyError == R.string.browser_wrong_password) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurface
                            )
                            PasswordField(
                                value = verifyPassword,
                                onValueChange = { verifyPassword = it },
                                label = stringResource(R.string.word_password),
                                isError = verifyError == R.string.browser_wrong_password,
                                onDone = {
                                    if (verifyPassword.isNotEmpty()) {
                                        val entered = verifyPassword
                                        verifyPassword = ""
                                        vm.verifyArchive(verifyFile, entered)
                                    }
                                }
                            )
                            Button(
                                onClick = {
                                    val entered = verifyPassword
                                    verifyPassword = ""
                                    vm.verifyArchive(verifyFile, entered)
                                },
                                enabled = verifyPassword.isNotEmpty()
                            ) { Text(stringResource(R.string.browser_verify_with_password)) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = vm::closeVerify) { Text(stringResource(R.string.action_ok)) }
            }
        )
    }

    if ((activeOp != null && dialogVisible) || verifyActive) {
        val op = activeOp
        if (op != null && dialogVisible) {
            val hasTotal = op.total > 0L
            val fraction = op.fraction ?: 0f
            val percent = (fraction * 100).toInt()
            AlertDialog(
                onDismissRequest = {},
                title = {
                    Text(
                        stringResource(
                            if (op.kind == TaskKind.COMPRESS) R.string.browser_compressing else R.string.browser_extracting
                        )
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(op.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (hasTotal) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                stringResource(
                                    R.string.browser_progress_of,
                                    com.kerneldroid.karchiver.data.formatBytes(op.done),
                                    com.kerneldroid.karchiver.data.formatBytes(op.total),
                                    percent
                                )
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(stringResource(R.string.browser_working))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { vm.hideProgressDialog() }) { Text(stringResource(R.string.browser_hide)) }
                },
                dismissButton = {
                    TextButton(onClick = { vm.cancelArchiveOp(context) }) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.browser_working_with_archive)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.browser_verifying_archive))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { vm.cancelArchiveOp() }) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }
    }

    createKind?.let { kind ->
        CreateNameDialog(
            kind = kind,
            onConfirm = { name ->
                createKind = null
                if (kind == CreateKind.FOLDER) {
                    vm.createFolder(name) { r ->
                        scope.launch {
                            val res = snackbar.showSnackbar(
                                message = context.getString(
                                    if (r.isSuccess) R.string.browser_folder_created else R.string.browser_create_folder_failed
                                ),
                                actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                duration = SnackbarDuration.Short
                            )
                            if (res == SnackbarResult.ActionPerformed) {
                                vm.undo()
                            }
                        }
                    }
                } else {
                    vm.createFile(name) { r ->
                        scope.launch {
                            val res = snackbar.showSnackbar(
                                message = context.getString(
                                    if (r.isSuccess) R.string.browser_file_created else R.string.browser_create_file_failed
                                ),
                                actionLabel = if (r.isSuccess) context.getString(R.string.action_undo) else null,
                                duration = SnackbarDuration.Short
                            )
                            if (res == SnackbarResult.ActionPerformed) {
                                vm.undo()
                            }
                        }
                    }
                }
            },
            onDismiss = { createKind = null }
        )
    }
}


internal fun isResourceLimitError(e: Throwable?): Boolean {
    val msg = e?.message ?: return false
    return msg.contains("compression ratio", ignoreCase = true) ||
        msg.contains("exceeds limit", ignoreCase = true) ||
        msg.contains("entry limit", ignoreCase = true) ||
        msg.contains("total size", ignoreCase = true)
}

private fun safeDirSizeBytes(root: File, maxEntries: Int = 25_000): Long {
    var total = 0L
    var visited = 0
    val stack = ArrayDeque<File>()
    stack.addLast(root)
    while (stack.isNotEmpty() && visited < maxEntries) {
        val current = stack.removeLast()
        val isSymlink = runCatching { Files.isSymbolicLink(current.toPath()) }.getOrDefault(false)
        if (isSymlink) continue
        visited++
        if (current.isFile) {
            total += current.length().coerceAtLeast(0L)
        } else if (current.isDirectory) {
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (visited + stack.size >= maxEntries) break
                stack.addLast(child)
            }
        }
    }
    return total
}

internal fun collectSplitArchiveVolumes(file: File): List<File> {
    val parent = file.parentFile ?: return listOf(file)
    val siblings = parent.listFiles()?.filter { it.isFile } ?: return listOf(file)
    val name = file.name
    val lower = name.lowercase(java.util.Locale.US)
    val matched = LinkedHashMap<String, File>()

    fun addAll(predicate: (String) -> Boolean) {
        for (candidate in siblings) {
            if (predicate(candidate.name.lowercase(java.util.Locale.US))) {
                matched[candidate.absolutePath] = candidate
            }
        }
    }

    val zipDotIdx = lower.lastIndexOf(".zip.")
    val sevenDotIdx = lower.lastIndexOf(".7z.")
    val partRarMatch = Regex("^(.+)\\.part\\d+\\.rar$").matchEntire(lower)
    val zSplitMatch = Regex("^(.+)\\.z\\d+$").matchEntire(lower)
    val rSplitMatch = Regex("^(.+)\\.r\\d{2,}$").matchEntire(lower)

    when {
        zipDotIdx >= 0 && lower.substring(zipDotIdx + 5).let { it.isNotEmpty() && it.all(Char::isDigit) } -> {
            val prefix = lower.substring(0, zipDotIdx + 5)
            addAll { n -> n.startsWith(prefix) && n.substring(prefix.length).let { it.isNotEmpty() && it.all(Char::isDigit) } }
        }
        sevenDotIdx >= 0 && lower.substring(sevenDotIdx + 4).let { it.isNotEmpty() && it.all(Char::isDigit) } -> {
            val prefix = lower.substring(0, sevenDotIdx + 4)
            addAll { n -> n.startsWith(prefix) && n.substring(prefix.length).let { it.isNotEmpty() && it.all(Char::isDigit) } }
        }
        partRarMatch != null -> {
            val base = Regex.escape(partRarMatch.groupValues[1])
            val siblingRegex = Regex("^$base\\.part\\d+\\.rar$")
            addAll { n -> siblingRegex.matches(n) }
        }
        zSplitMatch != null -> {
            val base = zSplitMatch.groupValues[1]
            val zRegex = Regex("^${Regex.escape(base)}\\.z\\d+$")
            addAll { n -> zRegex.matches(n) || n == "$base.zip" }
        }
        lower.endsWith(".zip") -> {
            val base = lower.removeSuffix(".zip")
            val zRegex = Regex("^${Regex.escape(base)}\\.z\\d+$")
            val hasZParts = siblings.any { zRegex.matches(it.name.lowercase(java.util.Locale.US)) }
            if (hasZParts) {
                addAll { n -> zRegex.matches(n) || n == lower }
            }
        }
        rSplitMatch != null -> {
            val base = rSplitMatch.groupValues[1]
            val rRegex = Regex("^${Regex.escape(base)}\\.r\\d{2,}$")
            addAll { n -> rRegex.matches(n) || n == "$base.rar" }
        }
        lower.endsWith(".rar") -> {
            val base = lower.removeSuffix(".rar")
            val rRegex = Regex("^${Regex.escape(base)}\\.r\\d{2,}$")
            val hasRParts = siblings.any { rRegex.matches(it.name.lowercase(java.util.Locale.US)) }
            if (hasRParts) {
                addAll { n -> rRegex.matches(n) || n == lower }
            }
        }
    }

    if (file.absolutePath !in matched) {
        matched[file.absolutePath] = file
    }
    return matched.values.toList()
}
