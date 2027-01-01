@file:OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.history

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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileCategoryFilters
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.data.history.HistoryEntry
import com.kerneldroid.karchiver.data.history.HistorySection
import com.kerneldroid.karchiver.data.history.groupHistory
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.data.history.sectionFor
import com.kerneldroid.karchiver.presentation.browser.copyPath
import com.kerneldroid.karchiver.presentation.browser.copyPaths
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
import java.io.File
import kotlinx.coroutines.launch

private enum class HistoryChipFilter { ARCHIVES, FREQUENT, DOCUMENTS }

private sealed interface HistoryRow {
    data class Header(val section: HistorySection, val count: Int) : HistoryRow
    data class Entry(val entry: HistoryEntry, val index: Int, val count: Int) : HistoryRow
}

@Composable
private fun sectionLabel(section: HistorySection): String = stringResource(
    when (section) {
        HistorySection.TODAY -> R.string.library_history_section_today
        HistorySection.YESTERDAY -> R.string.library_history_section_yesterday
        HistorySection.EARLIER -> R.string.library_history_section_earlier
    }
)

private fun buildRows(sections: List<Pair<HistorySection, List<HistoryEntry>>>): List<HistoryRow> {
    val rows = mutableListOf<HistoryRow>()
    sections.forEach { (section, entries) ->
        rows += HistoryRow.Header(section, entries.size)
        entries.forEachIndexed { index, entry ->
            rows += HistoryRow.Entry(entry, index, entries.size)
        }
    }
    return rows
}

private fun hasHiddenPathSegment(path: String, name: String): Boolean {
    if (name.startsWith(".")) return true
    var parent = File(path).parentFile
    while (parent != null) {
        if (parent.name.startsWith(".")) return true
        parent = parent.parentFile
    }
    return false
}

@Composable
fun HistoryScreen(
    onBack: () -> Unit,
    onOpenEntry: suspend (HistoryEntry) -> Boolean,
    onOpenInFolder: suspend (File) -> Boolean,
    viewMode: ViewMode = ViewMode.LIST,
    typeFilter: TypeFilter = TypeFilter.ALL,
    hideHidden: Boolean = false,
    equalShapes: Boolean = false,
    barLifted: Boolean = false,
) {
    val quoteCopyPath = LocalQuoteCopyPath.current
    val quickIconSelect = LocalQuickIconSelect.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val vm: HistoryViewModel = viewModel()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val hasAny by vm.hasAnyEntries.collectAsStateWithLifecycle()
    val query by vm.queryText.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val isGrid = viewMode == ViewMode.GRID
    val showScrollTop by remember {
        derivedStateOf {
            if (isGrid) gridState.firstVisibleItemIndex > 5 else listState.firstVisibleItemIndex > 3
        }
    }
    var searchActive by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var openMenu by remember { mutableStateOf<String?>(null) }
    var selectedChip by rememberSaveable { mutableStateOf<HistoryChipFilter?>(null) }
    var todayOnly by rememberSaveable { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = selectedPaths.isNotEmpty()
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val listCoords = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestSelected = rememberUpdatedState(selectedPaths)
    val latestOnSelectionChange = rememberUpdatedState<(Set<String>) -> Unit> { next ->
        openMenu = null
        selectedPaths = next
    }

    LaunchedEffect(entries) {
        if (selectedPaths.isNotEmpty()) {
            val valid = entries.mapTo(HashSet(entries.size)) { it.path }
            val pruned = selectedPaths.filterTo(LinkedHashSet()) { it in valid }
            if (pruned.size != selectedPaths.size) selectedPaths = pruned
        }
    }

    BackHandler(enabled = selectionMode) {
        selectedPaths = emptySet()
    }
    BackHandler(enabled = searchActive && !selectionMode) {
        searchActive = false
        vm.setQuery("")
    }

    val now = remember(entries, todayOnly) { System.currentTimeMillis() }
    val filteredEntries = remember(entries, selectedChip, todayOnly, hideHidden, typeFilter, now) {
        entries.filter { entry ->
            val matchesHidden = !hideHidden || !hasHiddenPathSegment(entry.path, entry.name)
            val matchesType = when (typeFilter) {
                TypeFilter.ALL -> true
                TypeFilter.FOLDERS -> entry.isDirectory
                TypeFilter.FILES -> !entry.isDirectory
            }
            val matchesToday = !todayOnly || sectionFor(entry.lastVisitedAt, now) == HistorySection.TODAY
            val matchesCategory = when (selectedChip) {
                null -> true
                HistoryChipFilter.ARCHIVES -> FileCategoryFilters.isArchive(entry.name, entry.isDirectory)
                HistoryChipFilter.FREQUENT -> entry.visitCount > 1
                HistoryChipFilter.DOCUMENTS -> FileCategoryFilters.isDocument(entry.extension, entry.isDirectory)
            }
            matchesHidden && matchesType && matchesToday && matchesCategory
        }
    }
    val rows = remember(filteredEntries, now) { buildRows(groupHistory(filteredEntries, now)) }
    val allVisibleSelected = filteredEntries.isNotEmpty() && filteredEntries.all { it.path in selectedPaths }
    val pathForRowIndex: (Int) -> String? = { i ->
        (rows.getOrNull(i - 1) as? HistoryRow.Entry)?.entry?.path
    }
    val latestPathForRowIndex = rememberUpdatedState(pathForRowIndex)

    fun toggleSelection(path: String) {
        openMenu = null
        selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
    }

    fun open(entry: HistoryEntry) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        scope.launch {
            if (!onOpenEntry(entry)) {
                val unavailableMessage = resources.getString(R.string.library_history_unavailable)
                val removeLabel = resources.getString(R.string.library_history_remove_action)
                val result = snackbar.showSnackbar(
                    message = unavailableMessage,
                    actionLabel = removeLabel
                )
                if (result == SnackbarResult.ActionPerformed) vm.remove(entry.path)
            }
        }
    }

    fun reveal(entry: HistoryEntry) {
        scope.launch {
            if (!onOpenInFolder(File(entry.path))) {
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
                label = "historyTopBarMode"
            ) { inSelection ->
                if (inSelection) {
                    var selectionMenuOpen by remember { mutableStateOf(false) }
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = Color.Transparent,
                            scrolledContainerColor = Color.Transparent
                        ),
                        navigationIcon = {
                            IconButton(onClick = { selectedPaths = emptySet() }) {
                                Icon(AppSymbols.Close, stringResource(R.string.action_cancel))
                            }
                        },
                        title = {
                            AnimatedContent(
                                targetState = selectedPaths.size,
                                transitionSpec = {
                                    val dir = if (targetState > initialState) 1 else -1
                                    (fadeIn(KArchiverMotion.fastFade) + slideInVertically(KArchiverMotion.snappySpatial) { dir * it / 2 }) togetherWith
                                        (fadeOut(KArchiverMotion.fastFade) + slideOutVertically(KArchiverMotion.snappySpatial) { -dir * it / 2 })
                                },
                                label = "historySelectedCount"
                            ) { n ->
                                Text(stringResource(R.string.browser_selected_count, n), style = MaterialTheme.typography.titleLarge)
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    selectedPaths = if (allVisibleSelected) {
                                        emptySet()
                                    } else {
                                        filteredEntries.mapTo(LinkedHashSet(filteredEntries.size)) { it.path }
                                    }
                                }
                            ) {
                                if (allVisibleSelected) {
                                    Icon(AppSymbols.Deselect, stringResource(R.string.browser_deselect_all))
                                } else {
                                    Icon(AppSymbols.SelectAll, stringResource(R.string.action_select_all))
                                }
                            }
                            Box {
                                IconButton(onClick = { selectionMenuOpen = true }) {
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
                                            text = { Text(stringResource(R.string.library_history_copy_path)) },
                                            leadingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                                            onClick = {
                                                selectionMenuOpen = false
                                                val chosen = filteredEntries.filter { it.path in selectedPaths }
                                                    .ifEmpty { entries.filter { it.path in selectedPaths } }
                                                if (chosen.isNotEmpty()) {
                                                    copyPaths(context, chosen.map { File(it.path) }, quoteCopyPath)
                                                    val msg = resources.getQuantityString(
                                                        R.plurals.library_history_paths_copied,
                                                        chosen.size,
                                                        chosen.size
                                                    )
                                                    selectedPaths = emptySet()
                                                    scope.launch { snackbar.showSnackbar(msg) }
                                                }
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    stringResource(R.string.library_history_remove_entry),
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
                                            onClick = {
                                                selectionMenuOpen = false
                                                val toRemove = selectedPaths.toList()
                                                selectedPaths = emptySet()
                                                vm.removeAll(toRemove)
                                                val msg = resources.getQuantityString(
                                                    R.plurals.library_history_removed_count,
                                                    toRemove.size,
                                                    toRemove.size
                                                )
                                                scope.launch { snackbar.showSnackbar(msg) }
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
                        placeholder = stringResource(R.string.library_history_search_hint),
                        label = "historySearchBar"
                    ) {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = Color.Transparent,
                                scrolledContainerColor = Color.Transparent
                            ),
                            title = { Text(stringResource(R.string.library_history_title)) },
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back))
                                }
                            },
                            actions = {
                                IconButton(onClick = { searchActive = true }) {
                                    Icon(AppSymbols.Search, stringResource(R.string.library_history_search_hint))
                                }
                                IconButton(onClick = { confirmClear = true }, enabled = hasAny) {
                                    Icon(AppSymbols.DeleteSweep, stringResource(R.string.library_desc_clear_history))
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
                HistoryEmptyState(hasAny = false)
            } else {
                val chipsHeader: @Composable () -> Unit = {
                    // Intentional single-line horizontal scroll keeps the filter strip compact
                    // while edge fades signal additional History quick filters off-screen.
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
                                selected = selectedChip == HistoryChipFilter.ARCHIVES,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    selectedChip = if (selectedChip == HistoryChipFilter.ARCHIVES) null else HistoryChipFilter.ARCHIVES
                                },
                                label = { Text(stringResource(R.string.library_filter_archives), style = chipStyle, maxLines = 1) },
                                leadingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(chipIconSize(compact))) }
                            )
                            FilterChip(
                                modifier = chipMod,
                                shapes = FilterChipDefaults.shapes(),
                                selected = selectedChip == HistoryChipFilter.FREQUENT,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    selectedChip = if (selectedChip == HistoryChipFilter.FREQUENT) null else HistoryChipFilter.FREQUENT
                                },
                                label = { Text(stringResource(R.string.library_history_filter_frequent), style = chipStyle, maxLines = 1) },
                                leadingIcon = { Icon(AppSymbols.Star, null, Modifier.size(chipIconSize(compact))) }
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
                                selected = selectedChip == HistoryChipFilter.DOCUMENTS,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    selectedChip = if (selectedChip == HistoryChipFilter.DOCUMENTS) null else HistoryChipFilter.DOCUMENTS
                                },
                                label = { Text(stringResource(R.string.library_recents_filter_documents), style = chipStyle, maxLines = 1) },
                                leadingIcon = { Icon(AppSymbols.Description, null, Modifier.size(chipIconSize(compact))) }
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
                                pathForIndex = latestPathForRowIndex,
                                onSelectionChange = latestOnSelectionChange
                            ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "history-chips", span = { GridItemSpan(maxLineSpan) }) {
                            chipsHeader()
                        }
                        if (rows.isEmpty()) {
                            item(key = "history-empty-filtered", span = { GridItemSpan(maxLineSpan) }) {
                                HistoryEmptyState(hasAny = true, modifier = Modifier.fillMaxWidth().padding(top = 64.dp))
                            }
                        } else {
                            rows.forEachIndexed { rowIdx, row ->
                                when (row) {
                                    is HistoryRow.Header -> item(
                                        key = "header-${row.section}",
                                        span = { GridItemSpan(maxLineSpan) }
                                    ) {
                                        SectionLabel(sectionLabel(row.section), row.count)
                                    }
                                    is HistoryRow.Entry -> item(key = row.entry.path) {
                                        val isSelected = row.entry.path in selectedPaths
                                        HistoryGridCard(
                                            entry = row.entry,
                                            selected = isSelected,
                                            selectionMode = selectionMode,
                                            equalShapes = equalShapes,
                                            menuOpen = !selectionMode && openMenu == row.entry.path,
                                            onMenuOpenChange = { open ->
                                                openMenu = if (open && !selectionMode) row.entry.path else null
                                            },
                                            onOpenInFolder = { reveal(row.entry) },
                                            onCopyPath = {
                                                copyPath(context, File(row.entry.path), quoteCopyPath)
                                                val copiedMessage = resources.getString(R.string.library_history_path_copied)
                                                scope.launch { snackbar.showSnackbar(copiedMessage) }
                                            },
                                            onRemove = { vm.remove(row.entry.path) },
                                            onClick = {
                                                if (selectionMode) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                    toggleSelection(row.entry.path)
                                                } else {
                                                    open(row.entry)
                                                }
                                            },
                                            onLongClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                baseSelection.value = latestSelected.value
                                                anchorIndex.intValue = rowIdx + 1
                                                toggleSelection(row.entry.path)
                                                longPressTick.intValue++
                                            }
                                        )
                                    }
                                }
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
                                pathForIndex = latestPathForRowIndex,
                                onSelectionChange = latestOnSelectionChange
                            ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                    ) {
                        item(key = "history-chips") {
                            chipsHeader()
                        }
                        if (rows.isEmpty()) {
                            item(key = "history-empty-filtered") {
                                HistoryEmptyState(hasAny = true, modifier = Modifier.fillParentMaxHeight(0.75f))
                            }
                        } else {
                            rows.forEachIndexed { rowIdx, row ->
                                when (row) {
                                    is HistoryRow.Header -> item(key = "header-${row.section}") {
                                        SectionLabel(sectionLabel(row.section), row.count)
                                    }
                                    is HistoryRow.Entry -> item(key = row.entry.path) {
                                        val isSelected = row.entry.path in selectedPaths
                                        HistoryItemRow(
                                            entry = row.entry,
                                            index = row.index,
                                            count = row.count,
                                            now = now,
                                            selected = isSelected,
                                            selectionMode = selectionMode,
                                            quickIconSelect = quickIconSelect,
                                            equalShapes = equalShapes,
                                            menuOpen = !selectionMode && openMenu == row.entry.path,
                                            onMenuOpenChange = { open ->
                                                openMenu = if (open && !selectionMode) row.entry.path else null
                                            },
                                            onClick = {
                                                if (selectionMode) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                    toggleSelection(row.entry.path)
                                                } else {
                                                    open(row.entry)
                                                }
                                            },
                                            onLongClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                baseSelection.value = latestSelected.value
                                                anchorIndex.intValue = rowIdx + 1
                                                toggleSelection(row.entry.path)
                                                longPressTick.intValue++
                                            },
                                            onIconClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                toggleSelection(row.entry.path)
                                            },
                                            onOpenInFolder = { reveal(row.entry) },
                                            onCopyPath = {
                                                copyPath(context, File(row.entry.path), quoteCopyPath)
                                                val copiedMessage = resources.getString(R.string.library_history_path_copied)
                                                scope.launch { snackbar.showSnackbar(copiedMessage) }
                                            },
                                            onRemove = { vm.remove(row.entry.path) }
                                        )
                                    }
                                }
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

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.library_history_clear_title)) },
            text = { Text(stringResource(R.string.library_history_clear_text)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmClear = false
                        vm.clear()
                        val clearedMessage = resources.getString(R.string.library_history_cleared)
                        scope.launch { snackbar.showSnackbar(clearedMessage) }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_history_clear_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

}

@Composable
private fun SectionLabel(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun HistoryItemRow(
    entry: HistoryEntry,
    index: Int,
    count: Int,
    now: Long,
    selected: Boolean,
    selectionMode: Boolean,
    quickIconSelect: Boolean,
    equalShapes: Boolean,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onIconClick: () -> Unit,
    onCopyPath: () -> Unit,
    onRemove: () -> Unit,
    onOpenInFolder: () -> Unit
) {
    val context = LocalContext.current
    val timeLabel = relativeTime(context, entry.lastVisitedAt, now)
    val visitsLabel = if (entry.visitCount > 1) {
        pluralStringResource(R.plurals.library_history_visits, entry.visitCount, entry.visitCount)
    } else null
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = KArchiverMotion.liquidColor,
        label = "historyRowColor"
    )
    val compact = LocalCompactBrowserRows.current
    SegmentedListItem(
        onClick = onClick,
        onLongClick = onLongClick,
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
                        if (quickIconSelect) Modifier.clickable(onClick = onIconClick)
                        else Modifier
                    ),
                contentAlignment = Alignment.Center
            ) {
                LibraryPreview(
                    remember(entry) {
                        com.kerneldroid.karchiver.data.FileItem(
                            file = java.io.File(entry.path),
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            extension = entry.name.substringAfterLast('.', "").lowercase(),
                            size = entry.size,
                            lastModified = entry.lastVisitedAt
                        )
                    }
                )
            }
        },
        supportingContent = if (compact) null else {
            {
                Text(
                    text = entry.path,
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
                label = "historyRowTrailing"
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
                    Box {
                        IconButton(onClick = { onMenuOpenChange(true) }) {
                            Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
                        }
                        DropdownMenuPopup(
                            expanded = menuOpen,
                            onDismissRequest = { onMenuOpenChange(false) }
                        ) {
                            DropdownMenuGroup(
                                shapes = MenuDefaults.groupShape(index = 0, count = 1)
                            ) {
                                if (!entry.isDirectory) {
                                    LibraryOpenFolderItem {
                                        onMenuOpenChange(false)
                                        onOpenInFolder()
                                    }
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.library_history_copy_path)) },
                                    leadingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                                    onClick = {
                                        onMenuOpenChange(false)
                                        onCopyPath()
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(R.string.library_history_remove_entry),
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
                                    onClick = {
                                        onMenuOpenChange(false)
                                        onRemove()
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
                    append(timeLabel)
                    if (visitsLabel != null) append(" • ").append(visitsLabel)
                    if (compact) append(" • ").append(entry.path)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HistoryGridCard(
    entry: HistoryEntry,
    selected: Boolean,
    selectionMode: Boolean,
    equalShapes: Boolean,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onOpenInFolder: () -> Unit,
    onCopyPath: () -> Unit,
    onRemove: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val folderLabel = stringResource(R.string.word_folder)
    val cornerRadius by animateDpAsState(
        targetValue = if (selected) 22.dp else 16.dp,
        animationSpec = KArchiverMotion.liquidCorner,
        label = "historyGridCorner"
    )
    val shape = RoundedCornerShape(cornerRadius)
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = KArchiverMotion.liquidColor,
        label = "historyGridColor"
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
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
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
                            file = java.io.File(entry.path),
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            extension = entry.name.substringAfterLast('.', "").lowercase(),
                            size = entry.size,
                            lastModified = entry.lastVisitedAt
                        )
                    }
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
                    text = if (entry.isDirectory) folderLabel else entry.extension.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (equalShapes) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
        GridCornerMenuButton(
            visible = !selectionMode,
            expanded = menuOpen,
            onExpandChange = onMenuOpenChange,
            contentDescription = stringResource(R.string.library_desc_more_options),
            modifier = Modifier.align(Alignment.TopEnd)
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = 1)
            ) {
                if (!entry.isDirectory) {
                    LibraryOpenFolderItem {
                        onMenuOpenChange(false)
                        onOpenInFolder()
                    }
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.library_history_copy_path)) },
                    leadingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                    onClick = {
                        onMenuOpenChange(false)
                        onCopyPath()
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.library_history_remove_entry),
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
                    onClick = {
                        onMenuOpenChange(false)
                        onRemove()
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
private fun HistoryEmptyState(hasAny: Boolean, modifier: Modifier = Modifier) {
    if (hasAny) {
        EmptyStateView(
            imageVector = SearchOffVector,
            title = stringResource(R.string.library_history_empty_filtered_title),
            subtitle = stringResource(R.string.library_history_empty_filtered_sub),
            modifier = modifier
        )
    } else {
        EmptyStateView(
            symbol = AppSymbols.History,
            title = stringResource(R.string.library_history_empty_title),
            subtitle = stringResource(R.string.library_history_empty_sub),
            filled = false,
            modifier = modifier
        )
    }
}
