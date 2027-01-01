@file:OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.trash

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.FluidSelectionBadge
import com.kerneldroid.karchiver.presentation.components.GridCornerMenuButton
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.LibraryOpenFolderItem

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserGridMinimum
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserListPadding
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserMinimumRow
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserTextGap
import com.kerneldroid.karchiver.presentation.browser.CompactChipStrip
import com.kerneldroid.karchiver.presentation.browser.LocalCompactBrowserRows
import com.kerneldroid.karchiver.presentation.browser.chipIconSize
import com.kerneldroid.karchiver.presentation.browser.chipSpacing
import com.kerneldroid.karchiver.presentation.browser.compactChipModifier
import com.kerneldroid.karchiver.presentation.browser.compactChipTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileCategoryFilters
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.data.trash.TrashEntry
import com.kerneldroid.karchiver.presentation.browser.LibraryPreview
import com.kerneldroid.karchiver.presentation.browser.LocalQuickIconSelect
import com.kerneldroid.karchiver.presentation.browser.dragSelectGrid
import com.kerneldroid.karchiver.presentation.browser.dragSelectList
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.SearchOffVector
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import kotlinx.coroutines.launch

private enum class TrashChipFilter { LARGE, ARCHIVES, MISSING }

private fun hasHiddenPathSegment(path: String, name: String): Boolean {
    if (name.startsWith(".")) return true
    var parent = java.io.File(path).parentFile
    while (parent != null) {
        if (parent.name.startsWith(".")) return true
        parent = parent.parentFile
    }
    return false
}

@Composable
fun TrashScreen(
    onBack: () -> Unit,
    onOpenInFolder: suspend (java.io.File) -> Boolean,
    elevationMode: String = "off",
    viewMode: ViewMode = ViewMode.LIST,
    typeFilter: TypeFilter = TypeFilter.ALL,
    hideHidden: Boolean = false,
    equalShapes: Boolean = false,
    barLifted: Boolean = false,
) {
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val quickIconSelect = LocalQuickIconSelect.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val vm: TrashViewModel = viewModel()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val missing by vm.missing.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val hasAny by vm.hasAnyEntries.collectAsStateWithLifecycle()
    val totalCount by vm.totalCount.collectAsStateWithLifecycle()
    val query by vm.queryText.collectAsStateWithLifecycle()
    var searchActive by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val isGrid = viewMode == ViewMode.GRID
    val showScrollTop by remember {
        derivedStateOf {
            if (isGrid) gridState.firstVisibleItemIndex > 5 else listState.firstVisibleItemIndex > 3
        }
    }
    var confirmEmpty by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<TrashEntry?>(null) }
    var pendingBatchDelete by remember { mutableStateOf<List<TrashEntry>>(emptyList()) }
    var selectedChip by rememberSaveable { mutableStateOf<TrashChipFilter?>(null) }
    var todayOnly by rememberSaveable { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = selectedIds.isNotEmpty()
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val listCoords = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestSelected = rememberUpdatedState(selectedIds)
    val latestOnSelectionChange = rememberUpdatedState<(Set<String>) -> Unit> { next ->
        selectedIds = next
    }

    LaunchedEffect(elevationMode) {
        vm.syncFromDisk(elevationMode)
    }

    LaunchedEffect(entries) {
        if (selectedIds.isNotEmpty()) {
            val valid = entries.mapTo(HashSet(entries.size)) { it.id }
            val pruned = selectedIds.filterTo(LinkedHashSet()) { it in valid }
            if (pruned.size != selectedIds.size) selectedIds = pruned
        }
    }

    val now = remember(entries, todayOnly) { System.currentTimeMillis() }
    val filteredEntries = remember(entries, missing, selectedChip, todayOnly, hideHidden, typeFilter, now) {
        val cutoff = now - FileCategoryFilters.DAY_MILLIS
        entries.filter { entry ->
            val matchesHidden = !hideHidden || !hasHiddenPathSegment(entry.originalPath, entry.name)
            val matchesType = when (typeFilter) {
                TypeFilter.ALL -> true
                TypeFilter.FOLDERS -> entry.isDirectory
                TypeFilter.FILES -> !entry.isDirectory
            }
            val matchesToday = !todayOnly || entry.deletedAt >= cutoff
            val matchesCategory = when (selectedChip) {
                null -> true
                TrashChipFilter.LARGE -> FileCategoryFilters.isLarge(entry.size, entry.isDirectory)
                TrashChipFilter.ARCHIVES -> FileCategoryFilters.isArchive(entry.name, entry.isDirectory)
                TrashChipFilter.MISSING -> missing.contains(entry.id)
            }
            matchesHidden && matchesType && matchesToday && matchesCategory
        }
    }
    val totalSize = remember(filteredEntries) { filteredEntries.sumOf { it.size } }
    val allVisibleSelected = filteredEntries.isNotEmpty() && filteredEntries.all { it.id in selectedIds }
    val selectedEntries = remember(entries, selectedIds) { entries.filter { it.id in selectedIds } }
    val restorableSelected = remember(selectedEntries, missing) {
        selectedEntries.filter { it.id !in missing }
    }
    val idForIndex: (Int) -> String? = { i -> filteredEntries.getOrNull(i - 1)?.id }
    val latestIdForIndex = rememberUpdatedState(idForIndex)

    fun toggleSelection(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    BackHandler(enabled = selectionMode) {
        selectedIds = emptySet()
    }
    BackHandler(enabled = searchActive && !selectionMode) {
        searchActive = false
        vm.setQuery("")
    }

    fun restore(entry: TrashEntry) {
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        vm.restore(entry, elevationMode) { result ->
            result.fold(
                onSuccess = { name ->
                    val message = if (name == entry.name) resources.getString(R.string.library_trash_restored, entry.name)
                    else resources.getString(R.string.library_trash_restored_as, name)
                    scope.launch {
                        snackbar.showSnackbar(message)
                    }
                },
                onFailure = { e ->
                    val message = if (e is com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied)
                        resources.getString(com.kerneldroid.karchiver.data.archive.moltMutationMessageRes(e))
                    else e.message ?: resources.getString(R.string.library_trash_restore_failed)
                    scope.launch { snackbar.showSnackbar(message) }
                }
            )
        }
    }

    fun restoreSelected() {
        val targets = restorableSelected
        if (targets.isEmpty() || busy) return
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        selectedIds = emptySet()
        vm.restoreAll(targets, elevationMode) { restored, failures ->
            val message = when {
                failures.isEmpty() -> resources.getQuantityString(
                    R.plurals.library_trash_restored_count,
                    restored,
                    restored
                )
                restored > 0 -> resources.getQuantityString(
                    R.plurals.library_trash_restored_count,
                    restored,
                    restored
                ) + " • " + resources.getString(R.string.library_trash_restore_failed)
                else -> resources.getString(R.string.library_trash_restore_failed)
            }
            scope.launch { snackbar.showSnackbar(message) }
        }
    }

    fun deleteForever(entry: TrashEntry) {
        vm.deleteForever(entry, elevationMode) { result ->
            val message = result.fold(
                onSuccess = { resources.getString(R.string.library_trash_deleted) },
                onFailure = { e ->
                    if (e is com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied)
                        resources.getString(com.kerneldroid.karchiver.data.archive.moltMutationMessageRes(e))
                    else e.message ?: resources.getString(R.string.library_trash_delete_failed)
                }
            )
            scope.launch {
                snackbar.showSnackbar(message)
            }
        }
    }

    fun deleteForeverSelected(targets: List<TrashEntry>) {
        if (targets.isEmpty() || busy) return
        selectedIds = emptySet()
        vm.deleteForeverAll(targets, elevationMode) { deleted, failures ->
            val message = when {
                failures.isEmpty() -> resources.getQuantityString(
                    R.plurals.library_trash_deleted_count,
                    deleted,
                    deleted
                )
                deleted > 0 -> resources.getQuantityString(
                    R.plurals.library_trash_deleted_count,
                    deleted,
                    deleted
                ) + " • " + resources.getString(R.string.library_trash_delete_failed)
                else -> resources.getString(R.string.library_trash_delete_failed)
            }
            scope.launch { snackbar.showSnackbar(message) }
        }
    }

    fun reveal(entry: TrashEntry) {
        scope.launch {
            // The original path is only historical metadata; the file is still in Trash.
            if (!onOpenInFolder(java.io.File(entry.storedPath))) {
                snackbar.showSnackbar(resources.getString(R.string.library_file_location_unavailable))
            }
        }
    }

    RoundedTopScaffold(
        barLifted = barLifted,
        snackbarHost = { DismissibleSnackbarHost(snackbar, if (!searchActive && showScrollTop) Modifier else Modifier.navigationBarsPadding()) },
        floatingActionButton = {
            if (!searchActive) {
                ScrollTopButton(
                    visible = showScrollTop,
                    standalone = true,
                    modifier = Modifier.navigationBarsPadding(),
                    onClick = {
                        scope.launch {
                            if (isGrid) gridState.animateScrollToItem(0)
                            else listState.animateScrollToItem(0)
                        }
                    }
                )
            }
        },
        topBar = {
            AnimatedContent(
                targetState = selectionMode,
                transitionSpec = {
                    val dir = if (targetState) -1 else 1
                    (fadeIn(KArchiverMotion.fastFade) +
                        slideInVertically(KArchiverMotion.snappySpatial) { dir * (it / 5) }) togetherWith
                        (fadeOut(KArchiverMotion.fastFade) +
                            slideOutVertically(KArchiverMotion.snappySpatial) { -dir * (it / 5) })
                },
                label = "trashTopBarMode"
            ) { inSelection ->
                if (inSelection) {
                    var selectionMenuOpen by remember { mutableStateOf(false) }
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = Color.Transparent,
                            scrolledContainerColor = Color.Transparent
                        ),
                        navigationIcon = {
                            IconButton(onClick = { selectedIds = emptySet() }) {
                                Icon(AppSymbols.Close, stringResource(R.string.action_cancel))
                            }
                        },
                        title = {
                            AnimatedContent(
                                targetState = selectedIds.size,
                                transitionSpec = {
                                    val dir = if (targetState > initialState) 1 else -1
                                    (fadeIn(KArchiverMotion.fastFade) + slideInVertically(KArchiverMotion.snappySpatial) { dir * it / 2 }) togetherWith
                                        (fadeOut(KArchiverMotion.fastFade) + slideOutVertically(KArchiverMotion.snappySpatial) { -dir * it / 2 })
                                },
                                label = "trashSelectedCount"
                            ) { n ->
                                Text(stringResource(R.string.browser_selected_count, n), style = MaterialTheme.typography.titleLarge)
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    selectedIds = if (allVisibleSelected) {
                                        emptySet()
                                    } else {
                                        filteredEntries.mapTo(LinkedHashSet(filteredEntries.size)) { it.id }
                                    }
                                },
                                enabled = !busy
                            ) {
                                if (allVisibleSelected) {
                                    Icon(AppSymbols.Deselect, stringResource(R.string.browser_deselect_all))
                                } else {
                                    Icon(AppSymbols.SelectAll, stringResource(R.string.action_select_all))
                                }
                            }
                            Box {
                                IconButton(
                                    onClick = { selectionMenuOpen = true },
                                    enabled = !busy
                                ) {
                                    Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
                                }
                                DropdownMenuPopup(
                                    expanded = selectionMenuOpen,
                                    onDismissRequest = { selectionMenuOpen = false }
                                ) {
                                    DropdownMenuGroup(
                                        shapes = MenuDefaults.groupShape(index = 0, count = 1)
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.library_desc_restore)) },
                                            leadingIcon = { Icon(AppSymbols.Restore, null, Modifier.size(20.dp)) },
                                            enabled = !busy && restorableSelected.isNotEmpty(),
                                            onClick = {
                                                selectionMenuOpen = false
                                                restoreSelected()
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    stringResource(R.string.library_desc_delete_forever),
                                                    color = MaterialTheme.colorScheme.error
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    AppSymbols.Delete,
                                                    null,
                                                    Modifier.size(20.dp),
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            },
                                            enabled = !busy && selectedEntries.isNotEmpty(),
                                            onClick = {
                                                selectionMenuOpen = false
                                                pendingBatchDelete = selectedEntries
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    )
                } else {
                    SearchableTopBar(
                        searchActive = searchActive,
                        query = query,
                        onQueryChange = vm::setQuery,
                        onCloseSearch = {
                            searchActive = false
                            vm.setQuery("")
                        },
                        placeholder = stringResource(R.string.library_trash_search_hint),
                        label = "trashSearchBar"
                    ) {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = Color.Transparent,
                                scrolledContainerColor = Color.Transparent
                            ),
                            title = { Text(stringResource(R.string.library_trash_title)) },
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back))
                                }
                            },
                            actions = {
                                IconButton(onClick = { searchActive = true }) {
                                    Icon(AppSymbols.Search, stringResource(R.string.library_trash_search_hint))
                                }
                                IconButton(
                                    onClick = { confirmEmpty = true },
                                    enabled = entries.isNotEmpty() && !busy
                                ) {
                                    Icon(AppSymbols.DeleteSweep, stringResource(R.string.library_desc_empty_trash))
                                }
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!hasAny) {
                TrashEmptyState(hasAny = false)
            } else {
                val chipsHeader: @Composable () -> Unit = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Intentional single-line horizontal scroll keeps the filter strip compact
                        // while edge fades signal additional Trash quick filters off-screen.
                        val chipScroll = rememberScrollState()
                        val compact = LocalCompactBrowserRows.current
                        CompactChipStrip {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalEdgeFade(chipScroll)
                                    .horizontalScroll(chipScroll)
                                    .padding(vertical = if (compact) 0.dp else 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(chipSpacing(compact)),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val chipMod = Modifier.compactChipModifier(compact)
                                val chipStyle = compactChipTextStyle(compact)
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedChip == TrashChipFilter.LARGE,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedChip = if (selectedChip == TrashChipFilter.LARGE) null else TrashChipFilter.LARGE
                                    },
                                    label = { Text(stringResource(R.string.library_filter_large), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Storage, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedChip == TrashChipFilter.ARCHIVES,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedChip = if (selectedChip == TrashChipFilter.ARCHIVES) null else TrashChipFilter.ARCHIVES
                                    },
                                    label = { Text(stringResource(R.string.library_filter_archives), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = todayOnly,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        todayOnly = !todayOnly
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_today), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Schedule, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedChip == TrashChipFilter.MISSING,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedChip = if (selectedChip == TrashChipFilter.MISSING) null else TrashChipFilter.MISSING
                                    },
                                    label = { Text(stringResource(R.string.library_trash_filter_missing), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.ErrorOutline, null, Modifier.size(chipIconSize(compact))) }
                                )
                            }
                        }
                        if (filteredEntries.isNotEmpty()) {
                            val summaryText = buildString {
                                append(resources.getQuantityString(R.plurals.library_trash_count, filteredEntries.size, filteredEntries.size))
                                if (totalSize > 0) append(" • ").append(formatBytes(totalSize))
                            }
                            Text(
                                text = summaryText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                if (isGrid) {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 112.dp),
                        state = gridState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { listCoords.value = it }
                            .dragSelectGrid(
                                gridState = gridState,
                                layoutCoords = listCoords,
                                longPressTick = longPressTick,
                                anchorIndex = anchorIndex,
                                baseSelection = baseSelection,
                                pathForIndex = latestIdForIndex,
                                onSelectionChange = latestOnSelectionChange
                            ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "trash-chips", span = { GridItemSpan(maxLineSpan) }) {
                            chipsHeader()
                        }
                        if (filteredEntries.isEmpty()) {
                            item(key = "trash-empty-filtered", span = { GridItemSpan(maxLineSpan) }) {
                                TrashEmptyState(hasAny = true, modifier = Modifier.fillMaxWidth().padding(top = 64.dp))
                            }
                        } else {
                            gridItemsIndexed(filteredEntries, key = { _, entry -> entry.id }) { index, entry ->
                                val isSelected = entry.id in selectedIds
                                TrashGridCard(
                                    entry = entry,
                                    missing = missing.contains(entry.id),
                                    selected = isSelected,
                                    selectionMode = selectionMode,
                                    equalShapes = equalShapes,
                                    enabled = !busy,
                                    onOpenInFolder = { reveal(entry) },
                                    onRestore = { restore(entry) },
                                    onDelete = { pendingDelete = entry },
                                    onClick = {
                                        if (selectionMode) {
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            toggleSelection(entry.id)
                                        }
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        baseSelection.value = latestSelected.value
                                        anchorIndex.intValue = index + 1
                                        toggleSelection(entry.id)
                                        longPressTick.intValue++
                                    }
                                )
                            }
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Spacer(Modifier.navigationBarsPadding())
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { listCoords.value = it }
                            .dragSelectList(
                                listState = listState,
                                layoutCoords = listCoords,
                                longPressTick = longPressTick,
                                anchorIndex = anchorIndex,
                                baseSelection = baseSelection,
                                pathForIndex = latestIdForIndex,
                                onSelectionChange = latestOnSelectionChange
                            ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                    ) {
                        item(key = "trash-chips") {
                            chipsHeader()
                        }
                        if (filteredEntries.isEmpty()) {
                            item(key = "trash-empty-filtered") {
                                TrashEmptyState(hasAny = true, modifier = Modifier.fillParentMaxHeight(0.75f))
                            }
                        } else {
                            itemsIndexed(filteredEntries, key = { _, entry -> entry.id }) { index, entry ->
                                val isSelected = entry.id in selectedIds
                                TrashItemRow(
                                    entry = entry,
                                    index = index,
                                    count = filteredEntries.size,
                                    now = now,
                                    missing = missing.contains(entry.id),
                                    selected = isSelected,
                                    selectionMode = selectionMode,
                                    quickIconSelect = quickIconSelect,
                                    equalShapes = equalShapes,
                                    enabled = !busy,
                                    onClick = {
                                        if (selectionMode) {
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            toggleSelection(entry.id)
                                        }
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        baseSelection.value = latestSelected.value
                                        anchorIndex.intValue = index + 1
                                        toggleSelection(entry.id)
                                        longPressTick.intValue++
                                    },
                                    onIconClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                        toggleSelection(entry.id)
                                    },
                                    onOpenInFolder = { reveal(entry) },
                                    onRestore = { restore(entry) },
                                    onDelete = { pendingDelete = entry }
                                )
                            }
                        }
                        item {
                            Spacer(Modifier.navigationBarsPadding())
                        }
                    }
                }
            }
        }
    }

    if (confirmEmpty) {
        val emptyText = resources.getQuantityString(R.plurals.library_trash_empty_text, totalCount, totalCount)
        AlertDialog(
            onDismissRequest = { confirmEmpty = false },
            title = { Text(stringResource(R.string.library_trash_empty_title)) },
            text = {
                Text(emptyText)
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmEmpty = false
                        vm.empty(elevationMode) { result ->
                            val message = result.fold(
                                onSuccess = { resources.getString(R.string.library_trash_emptied) },
                                onFailure = { e -> e.message ?: resources.getString(R.string.library_trash_empty_failed) }
                            )
                            scope.launch {
                                snackbar.showSnackbar(message)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_trash_empty_confirm_all))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmEmpty = false }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.library_trash_delete_title)) },
            text = { Text(stringResource(R.string.library_trash_delete_text, entry.name)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDelete = null
                        deleteForever(entry)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_trash_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

    if (pendingBatchDelete.isNotEmpty()) {
        val targets = pendingBatchDelete
        val batchText = resources.getQuantityString(
            R.plurals.library_trash_delete_selected_text,
            targets.size,
            targets.size
        )
        AlertDialog(
            onDismissRequest = { pendingBatchDelete = emptyList() },
            title = { Text(stringResource(R.string.library_trash_delete_title)) },
            text = { Text(batchText) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingBatchDelete = emptyList()
                        deleteForeverSelected(targets)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_trash_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingBatchDelete = emptyList() }) {
                    Text(stringResource(R.string.library_action_cancel))
                }
            }
        )
    }

}

@Composable
private fun TrashItemRow(
    entry: TrashEntry,
    index: Int,
    count: Int,
    now: Long,
    missing: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    quickIconSelect: Boolean,
    equalShapes: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onIconClick: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onOpenInFolder: () -> Unit
) {
    val context = LocalContext.current
    val timeLabel = relativeTime(context, entry.deletedAt, now)
    val missingLabel = stringResource(R.string.library_trash_missing)
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = KArchiverMotion.liquidColor,
        label = "trashRowColor"
    )
    val compact = LocalCompactBrowserRows.current
    SegmentedListItem(
        onClick = onClick,
        onLongClick = onLongClick,
        enabled = enabled,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = containerColor
        ),
        modifier = if (compact) Modifier.heightIn(min = CompactBrowserMinimumRow) else Modifier,
        contentPadding = if (compact) CompactBrowserListPadding else ListItemDefaults.ContentPadding,
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .then(
                        if (quickIconSelect && enabled) Modifier.clickable(onClick = onIconClick)
                        else Modifier
                    ),
                contentAlignment = Alignment.Center
            ) {
                LibraryPreview(
                    remember(entry) {
                        com.kerneldroid.karchiver.data.FileItem(
                            file = java.io.File(entry.storedPath),
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            extension = entry.name.substringAfterLast('.', "").lowercase(),
                            size = entry.size,
                            lastModified = entry.deletedAt
                        )
                    },
                    available = !missing
                )
            }
        },
        supportingContent = if (compact) null else {
            {
                Text(
                    text = entry.originalPath,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        trailingContent = {
            AnimatedContent(
                targetState = selectionMode,
                transitionSpec = {
                    (fadeIn(KArchiverMotion.fastFade) + scaleIn(KArchiverMotion.liquidBadgeIn, initialScale = 0.72f)) togetherWith
                        (fadeOut(KArchiverMotion.fastFade) + scaleOut(KArchiverMotion.liquidBadgeOut, targetScale = 0.72f))
                },
                label = "trashRowTrailing"
            ) { inSelection ->
                if (inSelection) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        FluidSelectionBadge(
                            selected = selected,
                            contentDescription = stringResource(R.string.browser_selected),
                            size = 22.dp
                        )
                    }
                } else {
                    var menuOpen by remember(entry.id) { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menuOpen = true }, enabled = enabled) {
                            Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
                        }
                        DropdownMenuPopup(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            DropdownMenuGroup(
                                shapes = MenuDefaults.groupShape(index = 0, count = 1)
                            ) {
                                if (!entry.isDirectory) {
                                    LibraryOpenFolderItem(enabled && !missing) {
                                        menuOpen = false
                                        onOpenInFolder()
                                    }
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.library_desc_restore)) },
                                    leadingIcon = { Icon(AppSymbols.Restore, null, Modifier.size(20.dp)) },
                                    enabled = enabled && !missing,
                                    onClick = {
                                        menuOpen = false
                                        onRestore()
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(R.string.library_desc_delete_forever),
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            AppSymbols.Delete,
                                            null,
                                            Modifier.size(20.dp),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    enabled = enabled,
                                    onClick = {
                                        menuOpen = false
                                        onDelete()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    ) {
        Column(verticalArrangement = if (compact) Arrangement.spacedBy(CompactBrowserTextGap) else Arrangement.Top) {
            Text(
                text = entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (equalShapes) {
                    Modifier.basicMarquee(initialDelayMillis = 1200, repeatDelayMillis = 2200)
                } else {
                    Modifier
                }
            )
            Text(
                text = buildString {
                    if (missing) append(missingLabel).append(" • ")
                    if (!entry.isDirectory) append(formatBytes(entry.size)).append(" • ")
                    append(timeLabel)
                    if (compact) append(" • ").append(entry.originalPath)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (missing) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TrashGridCard(
    entry: TrashEntry,
    missing: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    equalShapes: Boolean,
    enabled: Boolean,
    onOpenInFolder: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val folderLabel = stringResource(R.string.word_folder)
    val missingLabel = stringResource(R.string.library_trash_missing)
    var menuOpen by remember(entry.id) { mutableStateOf(false) }
    LaunchedEffect(selectionMode, enabled) {
        if (selectionMode || !enabled) menuOpen = false
    }
    val cornerRadius by animateDpAsState(
        targetValue = if (selected) 22.dp else 16.dp,
        animationSpec = KArchiverMotion.liquidCorner,
        label = "trashGridCorner"
    )
    val shape = RoundedCornerShape(cornerRadius)
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = KArchiverMotion.liquidColor,
        label = "trashGridColor"
    )
    val compact = LocalCompactBrowserRows.current
    Box {
        Surface(
            color = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = shape,
            modifier = Modifier
                .fillMaxWidth()
                .then(when {
                    equalShapes && compact -> Modifier.heightIn(min = CompactBrowserGridMinimum)
                    equalShapes -> Modifier.height(120.dp)
                    else -> Modifier
                })
                .clip(shape)
                .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
        ) {
            Column(
                modifier = if (equalShapes) {
                    Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp)
                } else {
                    Modifier.padding(if (compact) 10.dp else 14.dp)
                },
                verticalArrangement = if (equalShapes) {
                    Arrangement.spacedBy(if (compact) 4.dp else 6.dp, Alignment.CenterVertically)
                } else {
                    Arrangement.spacedBy(if (compact) 4.dp else 8.dp)
                },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LibraryPreview(
                    remember(entry) {
                        com.kerneldroid.karchiver.data.FileItem(
                            file = java.io.File(entry.storedPath),
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            extension = entry.name.substringAfterLast('.', "").lowercase(),
                            size = entry.size,
                            lastModified = entry.deletedAt
                        )
                    },
                    available = !missing
                )
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = if (equalShapes) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = if (equalShapes) {
                        Modifier.basicMarquee(initialDelayMillis = 1200, repeatDelayMillis = 2200)
                    } else {
                        Modifier
                    }
                )
                Text(
                    text = when {
                        missing -> missingLabel
                        entry.isDirectory -> folderLabel
                        else -> entry.name.substringAfterLast('.', "").uppercase()
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (missing) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (equalShapes) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
        GridCornerMenuButton(
            visible = !selectionMode,
            expanded = menuOpen,
            onExpandChange = { menuOpen = it },
            contentDescription = stringResource(R.string.library_desc_more_options),
            modifier = Modifier.align(Alignment.TopEnd),
            enabled = enabled
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = 1)
            ) {
                if (!entry.isDirectory) {
                    LibraryOpenFolderItem(enabled && !missing) {
                        menuOpen = false
                        onOpenInFolder()
                    }
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.library_desc_restore)) },
                    leadingIcon = { Icon(AppSymbols.Restore, null, Modifier.size(20.dp)) },
                    enabled = enabled && !missing,
                    onClick = {
                        menuOpen = false
                        onRestore()
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.library_desc_delete_forever),
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    leadingIcon = {
                        Icon(
                            AppSymbols.Delete,
                            null,
                            Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    enabled = enabled,
                    onClick = {
                        menuOpen = false
                        onDelete()
                    }
                )
            }
        }
        FluidSelectionBadge(
            selected = selected,
            contentDescription = stringResource(R.string.browser_selected),
            size = 22.dp,
            haloBorder = true,
            modifier = Modifier.align(Alignment.TopStart).padding(7.dp)
        )
    }
}

@Composable
private fun TrashEmptyState(hasAny: Boolean, modifier: Modifier = Modifier) {
    if (hasAny) {
        EmptyStateView(
            imageVector = SearchOffVector,
            title = stringResource(R.string.library_trash_empty_filtered_title),
            subtitle = stringResource(R.string.library_trash_empty_filtered_sub),
            modifier = modifier
        )
    } else {
        EmptyStateView(
            symbol = AppSymbols.Delete,
            title = stringResource(R.string.library_trash_empty_state_title),
            subtitle = stringResource(R.string.library_trash_empty_state_sub),
            filled = false,
            modifier = modifier
        )
    }
}
