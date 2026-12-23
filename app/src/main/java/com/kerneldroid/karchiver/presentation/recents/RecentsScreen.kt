@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.recents

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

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
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import kotlinx.coroutines.launch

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
    val rawItems by vm.recents.collectAsStateWithLifecycle()
    var archivesOnly by rememberSaveable { mutableStateOf(false) }
    val items = remember(rawItems, archivesOnly) {
        val base = if (archivesOnly) {
            rawItems.filter { !it.isDirectory && FormatRegistry.isArchiveFile(it.name) }
        } else {
            rawItems
        }
        base.sortedByDescending { it.lastModified }
    }
    val scanning by vm.recentsScanning.collectAsStateWithLifecycle()
    val scanned by vm.recentsScanned.collectAsStateWithLifecycle()
    val capped by vm.recentsCapped.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.loadRecents() }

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
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    shapes = FilterChipDefaults.shapes(),
                                    selected = archivesOnly,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                        archivesOnly = !archivesOnly
                                    },
                                    label = { Text(stringResource(R.string.library_recents_filter_archives)) },
                                    leadingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(18.dp)) }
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
