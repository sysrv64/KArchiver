@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.recents

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import kotlinx.coroutines.launch

private enum class RecentsCategory { ARCHIVES, APKS, DOCUMENTS, MEDIA }

private val ApkExtensions = setOf("apk", "xapk", "apkm", "apks")
private val DocumentExtensions = setOf(
    "pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
    "csv", "json", "xml", "rtf", "epub", "log", "odt", "ods"
)
private val MediaExtensions = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
    "mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp",
    "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac"
)
private const val DAY_MILLIS = 24L * 60L * 60L * 1000L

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
    barLifted: Boolean = false,

) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val showScrollTop by remember { derivedStateOf { listState.firstVisibleItemIndex > 4 } }
    val browserState by vm.state.collectAsStateWithLifecycle()
    val rawItems by vm.recents.collectAsStateWithLifecycle()
    var selectedCategory by rememberSaveable { mutableStateOf<RecentsCategory?>(null) }
    var todayOnly by rememberSaveable { mutableStateOf(false) }
    val filterNow = remember(rawItems, todayOnly) { System.currentTimeMillis() }
    val items = remember(rawItems, selectedCategory, todayOnly, browserState.hideHidden, browserState.typeFilter, filterNow) {
        val cutoff = filterNow - DAY_MILLIS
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
                    RecentsCategory.ARCHIVES -> !item.isDirectory && FormatRegistry.isArchiveFile(item.name)
                    RecentsCategory.APKS -> !item.isDirectory && item.extension.lowercase() in ApkExtensions
                    RecentsCategory.DOCUMENTS -> !item.isDirectory && item.extension.lowercase() in DocumentExtensions
                    RecentsCategory.MEDIA -> !item.isDirectory && item.extension.lowercase() in MediaExtensions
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

    RoundedTopScaffold(
        barLifted = barLifted,
        floatingActionButton = {
            ScrollTopButton(
                visible = showScrollTop,
                standalone = true,
                modifier = Modifier.navigationBarsPadding(),
                onClick = { scope.launch { listState.animateScrollToItem(0) } }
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
                            // Intentional single-line horizontal scroll keeps the filter strip compact
                            // while edge fades indicate additional quick filters off-screen.
                            val chipScroll = rememberScrollState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalEdgeFade(chipScroll)
                                    .horizontalScroll(chipScroll)
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.ARCHIVES,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.ARCHIVES) null else RecentsCategory.ARCHIVES
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_archives), maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(18.dp)) }
                                )
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = todayOnly,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        todayOnly = !todayOnly
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_today), maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Schedule, null, Modifier.size(18.dp)) }
                                )
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.APKS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.APKS) null else RecentsCategory.APKS
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_apks), maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Android, null, Modifier.size(18.dp)) }
                                )
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.DOCUMENTS,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.DOCUMENTS) null else RecentsCategory.DOCUMENTS
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_documents), maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Description, null, Modifier.size(18.dp)) }
                                )
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = selectedCategory == RecentsCategory.MEDIA,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        selectedCategory = if (selectedCategory == RecentsCategory.MEDIA) null else RecentsCategory.MEDIA
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_media), maxLines = 1) },
                                    leadingIcon = { Icon(AppSymbols.Image, null, Modifier.size(18.dp)) }
                                )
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
                            if (showEmptyState) {
                                RecentsEmptyState(Modifier.weight(1f))
                            }
                        }
                    }
                    itemsIndexed(items, key = { _, item -> item.file.absolutePath }) { index, item ->
                        RecentsRow(
                            item = item,
                            index = index,
                            count = items.size,
                            now = now,
                            onClick = { open(item) }
                        )
                    }
                    if (!showEmptyState) {
                        item { Spacer(Modifier.navigationBarsPadding()) }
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
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val folderLabel = stringResource(R.string.library_recents_folder)
    val fileLabel = stringResource(R.string.library_recents_file)
    val timeLabel = relativeTime(context, item.lastModified, now)
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        leadingContent = {
            Icon(
                if (item.isDirectory) AppSymbols.Folder
                else AppSymbols.InsertDriveFile,
                null
            )
        },
        supportingContent = {
            Text(
                text = item.file.parent ?: item.file.absolutePath,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    ) {
        Column {
            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = buildString {
                    append(if (item.isDirectory) folderLabel else item.extension.uppercase().ifEmpty { fileLabel })
                    if (!item.isDirectory) append(" • ").append(formatBytes(item.size))
                    append(" • ").append(timeLabel)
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
private fun RecentsEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.library_recents_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(R.string.library_recents_empty_sub),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}
