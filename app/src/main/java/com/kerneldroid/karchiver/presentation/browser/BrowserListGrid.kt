@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.SymbolIcon

import android.os.Environment
import android.text.format.Formatter
import android.content.pm.ResolveInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import com.kerneldroid.karchiver.presentation.components.KArchiverPasswordField
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.DirectoryAccessReason
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.grid.GridItemSpan
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.isRarArchive
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.nameWithoutArchiveExtension
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.presentation.components.CreateFabMenu
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.components.FileSearchField
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.sortLabel
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.detectBarHold
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import com.kerneldroid.karchiver.presentation.storage.deepestVolumeFor
import com.kerneldroid.karchiver.presentation.storage.isWithin
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.os.StatFs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private fun LazyListLayoutInfo.itemIndexAtY(y: Float): Int? {
    val py = y.roundToInt()
    return visibleItemsInfo.lastOrNull { it.offset <= py }?.index
}

private fun LazyGridLayoutInfo.itemIndexAt(x: Float, y: Float): Int? {
    val px = x.roundToInt()
    val py = y.roundToInt()
    val row = visibleItemsInfo.lastOrNull {
        it.row != LazyGridItemInfo.UnknownRow && it.offset.y <= py
    } ?: return null
    val rowTop = row.offset.y
    return visibleItemsInfo.asSequence()
        .filter { it.offset.y == rowTop && it.offset.x <= px }
        .maxByOrNull { it.offset.x }
        ?.index
}

private fun Modifier.dragSelectList(
    listState: LazyListState,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(listState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        var tracking = false
        var lastLo = -1
        var lastHi = -1
        var lastEmitted: Set<String>? = null
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (tracking) event.changes.forEach { it.consume() }
                break
            }
            if (!tracking && longPressTick.value != tickAtDown) tracking = true
            if (!tracking) continue
            event.changes.forEach { it.consume() }
            val y = change.position.y
            val edge = 56.dp.toPx()
            val scrollDelta = when {
                y < edge -> y - edge
                y > size.height - edge -> y - (size.height - edge)
                else -> 0f
            }
            if (scrollDelta != 0f) listState.dispatchRawDelta(scrollDelta * 0.5f)
            val idx = listState.layoutInfo.itemIndexAtY(y) ?: continue
            val lo = minOf(anchorIndex.value, idx)
            val hi = maxOf(anchorIndex.value, idx)
            if (lo == lastLo && hi == lastHi) continue
            lastLo = lo
            lastHi = hi
            val paths = baseSelection.value + (lo..hi).mapNotNull(pathForIndex.value)
            if (paths != lastEmitted) {
                lastEmitted = paths
                onSelectionChange.value(paths)
            }
        }
    }
}

private fun Modifier.dragSelectGrid(
    gridState: LazyGridState,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(gridState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        var tracking = false
        var lastLo = -1
        var lastHi = -1
        var lastEmitted: Set<String>? = null
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (tracking) event.changes.forEach { it.consume() }
                break
            }
            if (!tracking && longPressTick.value != tickAtDown) tracking = true
            if (!tracking) continue
            event.changes.forEach { it.consume() }
            val x = change.position.x
            val y = change.position.y
            val edge = 56.dp.toPx()
            val scrollDelta = when {
                y < edge -> y - edge
                y > size.height - edge -> y - (size.height - edge)
                else -> 0f
            }
            if (scrollDelta != 0f) gridState.dispatchRawDelta(scrollDelta * 0.5f)
            val idx = gridState.layoutInfo.itemIndexAt(x, y) ?: continue
            val lo = minOf(anchorIndex.value, idx)
            val hi = maxOf(anchorIndex.value, idx)
            if (lo == lastLo && hi == lastHi) continue
            lastLo = lo
            lastHi = hi
            val paths = baseSelection.value + (lo..hi).mapNotNull(pathForIndex.value)
            if (paths != lastEmitted) {
                lastEmitted = paths
                onSelectionChange.value(paths)
            }
        }
    }
}

@Composable
internal fun FileList(
    state: BrowserUiState,
    listState: LazyListState,
    onItemClick: (FileItem) -> Unit,
    onItemLongClick: (FileItem) -> Unit,
    onNavigateUp: (() -> Unit)? = null,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    onSelectionChange: (Set<String>) -> Unit = {},
    tabletGridState: LazyGridState = rememberLazyGridState(),
    headerContent: (@Composable () -> Unit)? = null
) {
    val extra = if (onNavigateUp != null) 1 else 0
    val dragOffset = extra + (if (headerContent != null) 1 else 0)
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val latestSelected = rememberUpdatedState(state.selected)
    val pathForIndex: (Int) -> String? = { i -> state.items.getOrNull(i - dragOffset)?.file?.absolutePath }
    val latestPathForIndex = rememberUpdatedState(pathForIndex)
    val latestOnSelectionChange = rememberUpdatedState(onSelectionChange)
    val adaptive = rememberAdaptiveLayoutInfo()
    if (adaptive.isExpanded) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 340.dp),
            state = tabletGridState,
            modifier = Modifier
                .fillMaxSize()
                .dragSelectGrid(
                    gridState = tabletGridState,
                    longPressTick = longPressTick,
                    anchorIndex = anchorIndex,
                    baseSelection = baseSelection,
                    pathForIndex = latestPathForIndex,
                    onSelectionChange = latestOnSelectionChange
                ),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (headerContent != null) {
                item(key = "list-header", span = { GridItemSpan(maxLineSpan) }) {
                    headerContent()
                }
            }
            if (onNavigateUp != null) {
                item(key = "parent-folder") {
                    ParentFolderRow(
                        index = 0,
                        count = 1,
                        onClick = onNavigateUp,
                        modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
                    )
                }
            }
            items(state.items.size, key = { state.items[it].file.absolutePath }) { index ->
                val item = state.items[index]
                FileRow(
                    item = item,
                    index = 0,
                    count = 1,
                    selected = state.selected.contains(item.file.absolutePath),
                    favorite = state.favorites.contains(item.file.absolutePath),
                    onClick = { onItemClick(item) },
                    onLongClick = {
                        baseSelection.value = latestSelected.value
                        anchorIndex.value = index + dragOffset
                        onItemLongClick(item)
                        longPressTick.value++
                    },
                    onIconClick = { onItemLongClick(item) },
                    enableThumbnails = enableThumbnails,
                    equalShapes = equalShapes,
                    modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
                )
            }
            if (state.items.isEmpty() && (!state.isLoading || state.accessIssue != null)) {
                item(key = "empty-or-blocked", span = { GridItemSpan(maxLineSpan) }) {
                    val issue = state.accessIssue
                    if (issue != null) {
                        AccessBlockedState(
                            issue = issue,
                            inlineInList = true,
                            groupedWithParent = false,
                            modifier = Modifier.fillMaxWidth().let { if (LocalMicroAnimationsEnabled.current) it.animateItem() else it }
                        )
                    } else {
                        EmptyState(
                            query = state.query,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp).let { if (LocalMicroAnimationsEnabled.current) it.animateItem() else it }
                        )
                    }
                }
            }
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .dragSelectList(
                listState = listState,
                longPressTick = longPressTick,
                anchorIndex = anchorIndex,
                baseSelection = baseSelection,
                pathForIndex = latestPathForIndex,
                onSelectionChange = latestOnSelectionChange
            ),
        contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
    ) {
        if (headerContent != null) {
            item(key = "list-header") {
                headerContent()
            }
        }
        val hasInlineBlocked = state.items.isEmpty() && state.accessIssue != null
        if (onNavigateUp != null) {
            item(key = "parent-folder") {
                ParentFolderRow(
                    index = 0,
                    count = if (hasInlineBlocked) 2 else state.items.size + 1,
                    onClick = onNavigateUp,
                    modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
                )
            }
        }
        items(state.items.size, key = { state.items[it].file.absolutePath }) { index ->
            val item = state.items[index]
            FileRow(
                item = item,
                index = index + extra,
                count = state.items.size + extra,
                selected = state.selected.contains(item.file.absolutePath),
                favorite = state.favorites.contains(item.file.absolutePath),
                onClick = { onItemClick(item) },
                onLongClick = {
                    baseSelection.value = latestSelected.value
                    anchorIndex.value = index + dragOffset
                    onItemLongClick(item)
                    longPressTick.value++
                },
                onIconClick = { onItemLongClick(item) },
                enableThumbnails = enableThumbnails,
                equalShapes = equalShapes,
                modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
            )
        }
        if (state.items.isEmpty() && (!state.isLoading || state.accessIssue != null)) {
            item(key = "empty-or-blocked") {
                val issue = state.accessIssue
                if (issue != null) {
                    AccessBlockedState(
                        issue = issue,
                        inlineInList = true,
                        groupedWithParent = onNavigateUp != null,
                        modifier = Modifier.fillMaxWidth().let { if (LocalMicroAnimationsEnabled.current) it.animateItem() else it }
                    )
                } else {
                    EmptyState(
                        query = state.query,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp).let { if (LocalMicroAnimationsEnabled.current) it.animateItem() else it }
                    )
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
internal fun FileGrid(
    state: BrowserUiState,
    gridState: LazyGridState,
    onItemClick: (FileItem) -> Unit,
    onItemLongClick: (FileItem) -> Unit,
    onNavigateUp: (() -> Unit)? = null,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    onSelectionChange: (Set<String>) -> Unit = {},
    headerContent: (@Composable () -> Unit)? = null
) {
    val extra = if (onNavigateUp != null) 1 else 0
    val dragOffset = extra + (if (headerContent != null) 1 else 0)
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val latestSelected = rememberUpdatedState(state.selected)
    val pathForIndex: (Int) -> String? = { i -> state.items.getOrNull(i - dragOffset)?.file?.absolutePath }
    val latestPathForIndex = rememberUpdatedState(pathForIndex)
    val latestOnSelectionChange = rememberUpdatedState(onSelectionChange)
    val adaptiveGrid = rememberAdaptiveLayoutInfo()
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = if (adaptiveGrid.isMediumOrExpanded) 144.dp else 104.dp),
        state = gridState,
        modifier = Modifier
            .fillMaxSize()
            .dragSelectGrid(
                gridState = gridState,
                longPressTick = longPressTick,
                anchorIndex = anchorIndex,
                baseSelection = baseSelection,
                pathForIndex = latestPathForIndex,
                onSelectionChange = latestOnSelectionChange
            ),
        contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (headerContent != null) {
            item(key = "list-header", span = { GridItemSpan(maxLineSpan) }) {
                headerContent()
            }
        }
        if (onNavigateUp != null) {
            item(key = "parent-folder") {
                ParentFolderCard(
                    onClick = onNavigateUp,
                    equalShapes = equalShapes,
                    modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
                )
            }
        }
        itemsIndexed(state.items, key = { _, item -> item.file.absolutePath }) { index, item ->
            FileGridCard(
                item = item,
                selected = state.selected.contains(item.file.absolutePath),
                favorite = state.favorites.contains(item.file.absolutePath),
                onClick = { onItemClick(item) },
                onLongClick = {
                    baseSelection.value = latestSelected.value
                    anchorIndex.value = index + dragOffset
                    onItemLongClick(item)
                    longPressTick.value++
                },
                enableThumbnails = enableThumbnails,
                equalShapes = equalShapes,
                modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
            )
        }
        if (state.items.isEmpty() && (!state.isLoading || state.accessIssue != null)) {
            item(key = "empty-or-blocked", span = { GridItemSpan(maxLineSpan) }) {
                val issue = state.accessIssue
                if (issue != null) {
                    AccessBlockedState(
                        issue = issue,
                        inlineInList = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                    )
                } else {
                    EmptyState(
                        query = state.query,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp)
                    )
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
internal fun ParentFolderRow(
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = modifier,
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    AppSymbols.ArrowUpward,
                    null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        supportingContent = {
            Text(
                stringResource(R.string.browser_parent_folder),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        trailingContent = {
            Icon(
                AppSymbols.ChevronRight,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    ) {
        Text(
            stringResource(R.string.browser_parent_folder_symbol),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun ParentFolderCard(
    onClick: () -> Unit,
    equalShapes: Boolean = false,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = shape,
        modifier = modifier
            .fillMaxWidth()
            .then(if (equalShapes) Modifier.height(120.dp) else Modifier)
            .clip(shape)
            .combinedClickable(onClick = onClick)
    ) {
        Column(
            modifier = if (equalShapes) {
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            } else {
                Modifier.padding(14.dp)
            },
            verticalArrangement = if (equalShapes) {
                Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
            } else {
                Arrangement.spacedBy(8.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    AppSymbols.ArrowUpward,
                    null,
                    modifier = Modifier.size(26.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                stringResource(R.string.browser_parent_folder_symbol),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                stringResource(R.string.browser_parent_folder),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (equalShapes) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

@Composable
internal fun FileRow(
    item: FileItem,
    index: Int,
    count: Int,
    selected: Boolean,
    favorite: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onIconClick: (() -> Unit)? = null,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    modifier: Modifier = Modifier
) {
    val quickIconSelect = LocalQuickIconSelect.current
    SegmentedListItem(
        onClick = onClick,
        onLongClick = onLongClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else if (favorite) MaterialTheme.colorScheme.surfaceContainerHighest
            else MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = modifier,
        leadingContent = {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(if (item.isDirectory) CircleShape else RoundedCornerShape(10.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest
                        )
                        .then(
                            if (quickIconSelect && onIconClick != null) {
                                Modifier.clickable(onClick = onIconClick)
                            } else {
                                Modifier
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    FileLeadingContent(
                        item = item,
                        tint = if (selected) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        iconModifier = Modifier,
                        enableThumbnails = enableThumbnails
                    )
                }
            },
            supportingContent = {
                Text(
                    item.snippet ?: metaText(item),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (favorite) {
                        Icon(
                            AppSymbols.Star, stringResource(R.string.browser_favorite),
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                when {
                    selected -> Icon(
                        AppSymbols.CheckCircle, stringResource(R.string.browser_selected),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    item.isDirectory -> Icon(
                        AppSymbols.ChevronRight, null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                }
            }
        ) {
            Text(
                item.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (equalShapes) {
                    Modifier.basicMarquee(initialDelayMillis = 1200, repeatDelayMillis = 2200)
                } else {
                    Modifier
                }
            )
        }
}

@Composable
private fun FileGridCard(
    item: FileItem,
    selected: Boolean,
    favorite: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(if (selected) 20.dp else 16.dp)
    Box(modifier = modifier) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else if (favorite) MaterialTheme.colorScheme.surfaceContainerHighest
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurface,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (equalShapes) Modifier.height(120.dp) else Modifier)
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            modifier = if (equalShapes) {
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            } else {
                Modifier.padding(14.dp)
            },
            verticalArrangement = if (equalShapes) {
                Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
            } else {
                Arrangement.spacedBy(8.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                FileLeadingContent(
                    item = item,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    iconModifier = Modifier.size(26.dp),
                    enableThumbnails = enableThumbnails
                )
            }
            Text(
                item.name,
                style = MaterialTheme.typography.labelMedium,
                maxLines = if (equalShapes) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = if (equalShapes) {
                    Modifier.basicMarquee(initialDelayMillis = 1200, repeatDelayMillis = 2200)
                } else {
                    Modifier
                }
            )
            Text(
                item.snippet ?: (if (item.isDirectory) stringResource(R.string.word_folder) else item.extension.uppercase()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (equalShapes) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
    if (selected) {
        Icon(
            AppSymbols.CheckCircle,
            stringResource(R.string.browser_selected),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp).size(18.dp)
        )
    }
    if (favorite) {
        Icon(
            AppSymbols.Star, stringResource(R.string.browser_favorite),
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(14.dp)
        )
    }
    }
}


@Composable
internal fun CenterLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        LoadingIndicator()
    }
}

@Composable
internal fun EmptyState(query: String, modifier: Modifier = Modifier.fillMaxSize()) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                AppSymbols.FolderOpen, null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                stringResource(if (query.isBlank()) R.string.empty_folder else R.string.browser_nothing_found),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun AccessBlockedState(
    issue: DirectoryAccessIssue,
    modifier: Modifier = Modifier.fillMaxSize(),
    inlineInList: Boolean = false,
    groupedWithParent: Boolean = false
) {
    val backend = issue.backendName ?: stringResource(R.string.browser_access_backend_fallback)
    val titleRes = when (issue.reason) {
        DirectoryAccessReason.DIRECTORY_NOT_FOUND -> R.string.browser_access_not_found_title
        DirectoryAccessReason.NOT_A_DIRECTORY -> R.string.browser_access_not_dir_title
        DirectoryAccessReason.IO_ERROR -> R.string.browser_access_io_error_title
        else -> R.string.browser_access_blocked_title
    }
    val reasonText = when (issue.reason) {
        DirectoryAccessReason.ANDROID_DATA_SCOPED_STORAGE ->
            stringResource(R.string.browser_access_reason_scoped_storage)
        DirectoryAccessReason.ELEVATED_SCOPE_DISABLED ->
            stringResource(R.string.browser_access_reason_scope_disabled, backend)
        DirectoryAccessReason.SHIZUKU_SELINUX_APP_PRIVATE ->
            stringResource(R.string.browser_access_reason_selinux_app_private, backend)
        DirectoryAccessReason.MISSING_ALL_FILES_PERMISSION ->
            stringResource(R.string.browser_access_reason_all_files_permission)
        DirectoryAccessReason.ELEVATED_REQUIRED_SYSTEM ->
            stringResource(R.string.browser_access_reason_system_protected)
        DirectoryAccessReason.ELEVATED_BACKEND_UNAVAILABLE ->
            stringResource(R.string.browser_access_reason_backend_unavailable, backend)
        DirectoryAccessReason.POSIX_PERMISSION_DENIED ->
            stringResource(R.string.browser_access_reason_posix_denied)
        DirectoryAccessReason.DIRECTORY_NOT_FOUND ->
            stringResource(R.string.browser_access_reason_not_found)
        DirectoryAccessReason.NOT_A_DIRECTORY ->
            stringResource(R.string.browser_access_reason_not_dir)
        DirectoryAccessReason.IO_ERROR ->
            stringResource(R.string.browser_access_reason_io_error)
    }
    val isMissingOrIo = issue.reason == DirectoryAccessReason.DIRECTORY_NOT_FOUND ||
        issue.reason == DirectoryAccessReason.NOT_A_DIRECTORY ||
        issue.reason == DirectoryAccessReason.IO_ERROR
    val cardShape = if (groupedWithParent) {
        ListItemDefaults.segmentedShapes(index = 1, count = 2).shape
    } else {
        ListItemDefaults.segmentedShapes(index = 0, count = 1).shape
    }
    val outerModifier = if (inlineInList) modifier else modifier.padding(horizontal = 12.dp, vertical = 12.dp)
    Box(outerModifier, contentAlignment = if (inlineInList) Alignment.TopCenter else Alignment.Center) {
        Surface(
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 248.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isMissingOrIo) {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    } else {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                    },
                    modifier = Modifier.size(52.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isMissingOrIo) AppSymbols.ErrorOutline else AppSymbols.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                            tint = if (isMissingOrIo) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            }
                        )
                    }
                }
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = reasonText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                val detail = issue.detail?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}


@Composable
internal fun metaText(item: FileItem): String {
    val type = if (item.isDirectory) {
        stringResource(R.string.word_folder)
    } else {
        val ext = item.extension.uppercase()
        if (ext.isEmpty()) stringResource(R.string.word_file) else ext
    }
    val size = if (item.isDirectory) "" else " | ${formatSize(item.size)}"
    val date = if (item.lastModified > 0) " | ${formatDate(item.lastModified)}" else ""
    return "$type$size$date"
}


internal fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0; if (kb < 1024) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0; if (mb < 1024) return String.format("%.1f MB", mb)
    val gb = mb / 1024.0; return String.format("%.2f GB", gb)
}

private val dateFormat = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue() = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
}

internal fun formatDate(ms: Long): String = dateFormat.get()!!.format(Date(ms))

