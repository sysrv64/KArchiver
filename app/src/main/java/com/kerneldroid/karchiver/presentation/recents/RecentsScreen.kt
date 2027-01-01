@file:OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.recents

import androidx.compose.foundation.ExperimentalFoundationApi
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileCategoryFilters
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.LibraryPreview
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import com.kerneldroid.karchiver.presentation.components.LibraryOpenFolderMenu
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.SearchOffVector
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import java.io.File
import kotlinx.coroutines.launch

private enum class RecentsCategory { ARCHIVES, APKS, DOCUMENTS, MEDIA }

private fun hasHiddenSegment(item: FileItem): Boolean {
    if (item.name.startsWith(".")) return true
    var parent = item.file.parentFile
    while (parent != null) {
        if (parent.name.startsWith(".")) return true
        parent = parent.parentFile
    }
    return false
}

@Composable
fun RecentsScreen(
    vm: BrowserViewModel,
    onBack: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenInFolder: suspend (File) -> Boolean,
    equalShapes: Boolean = false,
    barLifted: Boolean = false,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val browserState by vm.state.collectAsStateWithLifecycle()
    val isGrid = browserState.viewMode == ViewMode.GRID
    val showScrollTop by remember {
        derivedStateOf {
            if (isGrid) gridState.firstVisibleItemIndex > 5 else listState.firstVisibleItemIndex > 3
        }
    }
    val rawItems by vm.recents.collectAsStateWithLifecycle()
    var selectedCategory by rememberSaveable { mutableStateOf<RecentsCategory?>(null) }
    var todayOnly by rememberSaveable { mutableStateOf(false) }
    val filterNow = remember(rawItems, todayOnly) { System.currentTimeMillis() }
    val items = remember(rawItems, selectedCategory, todayOnly, browserState.hideHidden, browserState.typeFilter, filterNow) {
        val cutoff = filterNow - FileCategoryFilters.DAY_MILLIS
        rawItems
            .asSequence()
            .filter { !browserState.hideHidden || !hasHiddenSegment(it) }
            .filter {
                when (browserState.typeFilter) {
                    TypeFilter.ALL -> true
                    TypeFilter.FOLDERS -> it.isDirectory
                    TypeFilter.FILES -> !it.isDirectory
                }
            }
            .filter { !todayOnly || it.lastModified >= cutoff }
            .filter { item ->
                when (selectedCategory) {
                    null -> true
                    RecentsCategory.ARCHIVES -> FileCategoryFilters.isArchive(item.name, item.isDirectory)
                    RecentsCategory.APKS -> FileCategoryFilters.isApk(item.extension, item.isDirectory)
                    RecentsCategory.DOCUMENTS -> FileCategoryFilters.isDocument(item.extension, item.isDirectory)
                    RecentsCategory.MEDIA -> FileCategoryFilters.isMedia(item.extension, item.isDirectory)
                }
            }
            .sortedByDescending { it.lastModified }
            .toList()
    }
    val scanning by vm.recentsScanning.collectAsStateWithLifecycle()
    val scanned by vm.recentsScanned.collectAsStateWithLifecycle()
    val capped by vm.recentsCapped.collectAsStateWithLifecycle()

    LaunchedEffect(browserState.hideHidden) { vm.loadRecents() }

    val now = remember(items) { System.currentTimeMillis() }

    fun open(item: FileItem) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        when {
            item.isDirectory -> {
                vm.navigateTo(item.file)
                onOpenBrowser()
            }
            FormatRegistry.isArchiveFile(item.name) -> {
                val parent = item.file.parentFile
                if (parent != null) {
                    vm.navigateTo(parent)
                    onOpenBrowser()
                }
            }
            else -> vm.openFile(context, item.file)
        }
    }

    fun reveal(item: FileItem) {
        scope.launch {
            if (!onOpenInFolder(item.file)) {
                snackbar.showSnackbar(resources.getString(R.string.library_file_location_unavailable))
            }
        }
    }

    RoundedTopScaffold(
        barLifted = barLifted,
        snackbarHost = { DismissibleSnackbarHost(snackbar, if (showScrollTop) Modifier else Modifier.navigationBarsPadding()) },
        floatingActionButton = {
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
        },
        topBar = {
            TopAppBar(

                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                title = { Text(stringResource(R.string.library_recents_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back))
                    }
                },

            )
        }
    ) { padding ->
        val pullRefreshState = rememberPullToRefreshState()
        val showEmptyState = items.isEmpty() && !scanning
        Box(Modifier.fillMaxSize().padding(padding)) {
            PullToRefreshBox(
                isRefreshing = scanning,
                onRefresh = {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    vm.refreshRecents()
                },
                state = pullRefreshState,
                modifier = Modifier.fillMaxSize(),
                indicator = {}
            ) {
                val headerContent: @Composable () -> Unit = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // Intentional single-line horizontal scroll keeps the filter strip compact
                        // while edge fades indicate additional quick filters off-screen.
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
                                    selected = selectedCategory == RecentsCategory.ARCHIVES,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.ARCHIVES) null else RecentsCategory.ARCHIVES
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_archives), style = chipStyle, maxLines = 1) },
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
                                    selected = selectedCategory == RecentsCategory.APKS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.APKS) null else RecentsCategory.APKS
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_apks), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Android, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.DOCUMENTS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.DOCUMENTS) null else RecentsCategory.DOCUMENTS
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_documents), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Description, null, Modifier.size(chipIconSize(compact))) }
                                )
                                FilterChip(
                                    modifier = chipMod,
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.MEDIA,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.MEDIA) null else RecentsCategory.MEDIA
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_media), style = chipStyle, maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Image, null, Modifier.size(chipIconSize(compact))) }
                                )
                            }
                        }
                        if (scanning) {
                            LinearWavyProgressIndicator(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                            val scanningText = if (items.isEmpty()) stringResource(R.string.library_recents_scanning_storage)
                            else pluralStringResource(R.plurals.library_recents_scanning_folders, scanned, scanned)
                            Text(
                                text = scanningText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                            )
                        } else if (items.isNotEmpty()) {
                            val countText = if (capped) pluralStringResource(R.plurals.library_recents_newest_items, items.size, items.size)
                            else pluralStringResource(R.plurals.library_recents_count, items.size, items.size)
                            Text(
                                text = countText,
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
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "recents-header", span = { GridItemSpan(maxLineSpan) }) {
                            headerContent()
                        }
                        if (showEmptyState) {
                            item(key = "recents-empty", span = { GridItemSpan(maxLineSpan) }) {
                                RecentsEmptyState(
                                    hasAny = rawItems.isNotEmpty(),
                                    modifier = Modifier.fillMaxWidth().padding(top = 64.dp)
                                )
                            }
                        } else {
                            gridItemsIndexed(items, key = { _, item -> item.file.absolutePath }) { _, item ->
                                RecentsGridCard(
                                    item = item,
                                    equalShapes = equalShapes,
                                    onClick = { open(item) },
                                    onOpenInFolder = { reveal(item) }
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
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                    ) {
                        item(key = "recents-header") {
                            Column(
                                modifier = if (showEmptyState) {
                                    Modifier.fillParentMaxHeight().navigationBarsPadding()
                                } else {
                                    Modifier.fillMaxWidth()
                                }
                            ) {
                                headerContent()
                                if (showEmptyState) {
                                    RecentsEmptyState(hasAny = rawItems.isNotEmpty(), modifier = Modifier.weight(1f))
                                }
                            }
                        }
                        itemsIndexed(items, key = { _, item -> item.file.absolutePath }) { index, item ->
                            RecentsRow(
                                item = item,
                                index = index,
                                count = items.size,
                                now = now,
                                equalShapes = equalShapes,
                                onClick = { open(item) },
                                onOpenInFolder = { reveal(item) }
                            )
                        }
                        if (!showEmptyState) {
                            item { Spacer(Modifier.navigationBarsPadding()) }
                        }
                    }
                }
            }
            PullToRefreshDefaults.LoadingIndicator(
                state = pullRefreshState,
                isRefreshing = scanning,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun RecentsRow(
    item: FileItem,
    index: Int,
    count: Int,
    now: Long,
    equalShapes: Boolean,
    onClick: () -> Unit,
    onOpenInFolder: () -> Unit
) {
    val context = LocalContext.current
    val folderLabel = stringResource(R.string.library_recents_folder)
    val fileLabel = stringResource(R.string.library_recents_file)
    val compact = LocalCompactBrowserRows.current
    val timeLabel = relativeTime(context, item.lastModified, now)
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = if (compact) Modifier.heightIn(min = CompactBrowserMinimumRow) else Modifier,
        contentPadding = if (compact) CompactBrowserListPadding else ListItemDefaults.ContentPadding,
        leadingContent = {
            LibraryPreview(item)
        },
        supportingContent = if (compact) null else {
            {
                Text(
                    text = item.file.parent ?: item.file.absolutePath,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        trailingContent = if (item.isDirectory) null else {
            { LibraryOpenFolderMenu(onOpenInFolder) }
        }
    ) {
        Column(verticalArrangement = if (compact) Arrangement.spacedBy(CompactBrowserTextGap) else Arrangement.Top) {
            Text(
                text = item.name,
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
                    append(if (item.isDirectory) folderLabel else item.extension.uppercase().ifEmpty { fileLabel })
                    if (!item.isDirectory) append(" • ").append(formatBytes(item.size))
                    append(" • ").append(timeLabel)
                    if (compact) append(" • ").append(item.file.parent ?: item.file.absolutePath)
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
private fun RecentsGridCard(
    item: FileItem,
    equalShapes: Boolean,
    onClick: () -> Unit,
    onOpenInFolder: () -> Unit
) {
    val compact = LocalCompactBrowserRows.current
    val folderLabel = stringResource(R.string.word_folder)
    val shape = RoundedCornerShape(16.dp)
    Box {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
                .combinedClickable(onClick = onClick)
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
                LibraryPreview(item)
                Text(
                    text = item.name,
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
                    text = if (item.isDirectory) folderLabel else item.extension.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (equalShapes) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
        if (!item.isDirectory) {
            LibraryOpenFolderMenu(
                onOpen = onOpenInFolder,
                modifier = Modifier.align(Alignment.TopEnd),
                compactGrid = true
            )
        }
    }
}

@Composable
private fun RecentsEmptyState(hasAny: Boolean, modifier: Modifier = Modifier) {
    if (hasAny) {
        EmptyStateView(
            imageVector = SearchOffVector,
            title = stringResource(R.string.library_history_empty_filtered_title),
            subtitle = stringResource(R.string.library_history_empty_filtered_sub),
            modifier = modifier
        )
    } else {
        EmptyStateView(
            symbol = AppSymbols.Schedule,
            title = stringResource(R.string.library_recents_empty_title),
            subtitle = stringResource(R.string.library_recents_empty_sub),
            filled = false,
            modifier = modifier
        )
    }
}
