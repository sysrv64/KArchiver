@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import android.net.Uri
import androidx.compose.animation.core.tween
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import androidx.compose.ui.draganddrop.mimeTypes

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.data.FileItem
import androidx.compose.foundation.lazy.grid.GridItemSpan
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import java.io.File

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
    headerContent: (@Composable () -> Unit)? = null,
    contextActions: FileContextActions? = null,
    onDropUris: ((List<Uri>, File, () -> Unit) -> Unit)? = null,
    flashingFilePath: String? = null,
    bottomPadding: androidx.compose.ui.unit.Dp = 96.dp,
    scrollTag: String = BrowserFilesScrollTag,
    connectedSearchHeader: Boolean = false,
    centeredEmptyHeight: Dp? = null
) {
    val extra = if (onNavigateUp != null) 1 else 0
    val dragOffset = browserFileRowPrefix(headerContent != null, onNavigateUp != null)
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val listCoords = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestSelected = rememberUpdatedState(state.selected)
    val pathForIndex: (Int) -> String? = { i -> state.items.getOrNull(i - dragOffset)?.file?.absolutePath }
    val latestPathForIndex = rememberUpdatedState(pathForIndex)
    val latestOnSelectionChange = rememberUpdatedState(onSelectionChange)
    val adaptive = rememberAdaptiveLayoutInfo()
    val emptyMotion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val containerDropModifier = if (onDropUris != null) {
        val dropTarget = rememberUriDropTarget(targetDir = state.currentDir, onDropUris = onDropUris)
        Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { it.mimeTypes().isNotEmpty() },
            target = dropTarget
        )
    } else {
        Modifier
    }
    if (adaptive.isExpanded) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 340.dp),
            state = tabletGridState,
            modifier = Modifier
                .fillMaxSize()
                .testTag(scrollTag)
                .then(containerDropModifier)
                .onGloballyPositioned { listCoords.value = it }
                .dragSelectGrid(
                    gridState = tabletGridState,
                    layoutCoords = listCoords,
                    longPressTick = longPressTick,
                    anchorIndex = anchorIndex,
                    baseSelection = baseSelection,
                    pathForIndex = latestPathForIndex,
                    onSelectionChange = latestOnSelectionChange
                ),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = if (centeredEmptyHeight != null) 0.dp else bottomPadding),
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
                        anchorIndex.intValue = index + dragOffset
                        onItemLongClick(item)
                        longPressTick.intValue++
                    },
                    onIconClick = { onItemLongClick(item) },
                    enableThumbnails = enableThumbnails,
                    equalShapes = equalShapes,
                    contextActions = contextActions,
                    onDropUris = onDropUris,
                    modifier = (if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier)
                        .fileRevealHighlight(item.file.absolutePath == flashingFilePath)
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
                            filtered = state.quickFilter != null || state.typeFilter != TypeFilter.ALL,
                            modifier = Modifier.browserEmptyRowModifier(centeredEmptyHeight, 12.dp, if (headerContent != null) 8.dp else 0.dp)
                                .let { if (emptyMotion) it.animateItem(
                                    fadeInSpec = tween(BROWSER_EMPTY_MOTION_MILLIS),
                                    fadeOutSpec = tween(BROWSER_EMPTY_MOTION_MILLIS)
                                ) else it }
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
            .testTag(scrollTag)
            .then(containerDropModifier)
            .onGloballyPositioned { listCoords.value = it }
            .dragSelectList(
                listState = listState,
                layoutCoords = listCoords,
                longPressTick = longPressTick,
                anchorIndex = anchorIndex,
                baseSelection = baseSelection,
                pathForIndex = latestPathForIndex,
                onSelectionChange = latestOnSelectionChange
            ),
        contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = if (centeredEmptyHeight != null) 0.dp else bottomPadding),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
    ) {
        if (headerContent != null) {
            item(key = "list-header") {
                headerContent()
            }
        }
        val hasInlineBlocked = state.items.isEmpty() && state.accessIssue != null
        // The Sift card is a visual segment only. It consumes the existing lazy
        // header index, so drag/anchor/reveal offsets stay unchanged.
        val siftSegment = if (connectedSearchHeader) 1 else 0
        if (onNavigateUp != null) {
            item(key = "parent-folder") {
                ParentFolderRow(
                    index = siftSegment,
                    count = (if (hasInlineBlocked) 2 else state.items.size + 1) + siftSegment,
                    onClick = onNavigateUp,
                    modifier = if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier
                )
            }
        }
        items(state.items.size, key = { state.items[it].file.absolutePath }) { index ->
            val item = state.items[index]
            FileRow(
                item = item,
                index = index + extra + siftSegment,
                count = state.items.size + extra + siftSegment,
                selected = state.selected.contains(item.file.absolutePath),
                favorite = state.favorites.contains(item.file.absolutePath),
                onClick = { onItemClick(item) },
                onLongClick = {
                    baseSelection.value = latestSelected.value
                    anchorIndex.intValue = index + dragOffset
                    onItemLongClick(item)
                    longPressTick.intValue++
                },
                onIconClick = { onItemLongClick(item) },
                enableThumbnails = enableThumbnails,
                equalShapes = equalShapes,
                contextActions = contextActions,
                onDropUris = onDropUris,
                modifier = (if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier)
                    .fileRevealHighlight(item.file.absolutePath == flashingFilePath)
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
                        filtered = state.quickFilter != null || state.typeFilter != TypeFilter.ALL,
                        modifier = Modifier.browserEmptyRowModifier(centeredEmptyHeight, 8.dp,
                            if (headerContent != null) ListItemDefaults.SegmentedGap else 0.dp)
                            .let { if (emptyMotion) it.animateItem(
                                fadeInSpec = tween(BROWSER_EMPTY_MOTION_MILLIS),
                                fadeOutSpec = tween(BROWSER_EMPTY_MOTION_MILLIS)
                            ) else it }
                    )
                }
            }
        }
        if (centeredEmptyHeight == null) item { Spacer(Modifier.height(16.dp)) }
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
    headerContent: (@Composable () -> Unit)? = null,
    contextActions: FileContextActions? = null,
    onDropUris: ((List<Uri>, File, () -> Unit) -> Unit)? = null,
    flashingFilePath: String? = null,
    bottomPadding: androidx.compose.ui.unit.Dp = 96.dp,
    scrollTag: String = BrowserFilesScrollTag,
    centeredEmptyHeight: Dp? = null
) {
    val dragOffset = browserFileRowPrefix(headerContent != null, onNavigateUp != null)
    val longPressTick = remember { mutableIntStateOf(0) }
    val anchorIndex = remember { mutableIntStateOf(0) }
    val baseSelection = remember { mutableStateOf<Set<String>>(emptySet()) }
    val gridCoords = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestSelected = rememberUpdatedState(state.selected)
    val pathForIndex: (Int) -> String? = { i -> state.items.getOrNull(i - dragOffset)?.file?.absolutePath }
    val latestPathForIndex = rememberUpdatedState(pathForIndex)
    val latestOnSelectionChange = rememberUpdatedState(onSelectionChange)
    val adaptiveGrid = rememberAdaptiveLayoutInfo()
    val emptyMotion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val containerDropModifier = if (onDropUris != null) {
        val dropTarget = rememberUriDropTarget(targetDir = state.currentDir, onDropUris = onDropUris)
        Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { it.mimeTypes().isNotEmpty() },
            target = dropTarget
        )
    } else {
        Modifier
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = if (adaptiveGrid.isMediumOrExpanded) 144.dp else 104.dp),
        state = gridState,
        modifier = Modifier
            .fillMaxSize()
            .testTag(scrollTag)
            .then(containerDropModifier)
            .onGloballyPositioned { gridCoords.value = it }
            .dragSelectGrid(
                gridState = gridState,
                layoutCoords = gridCoords,
                longPressTick = longPressTick,
                anchorIndex = anchorIndex,
                baseSelection = baseSelection,
                pathForIndex = latestPathForIndex,
                onSelectionChange = latestOnSelectionChange
            ),
        contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = if (centeredEmptyHeight != null) 0.dp else bottomPadding),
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
                    anchorIndex.intValue = index + dragOffset
                    onItemLongClick(item)
                    longPressTick.intValue++
                },
                enableThumbnails = enableThumbnails,
                equalShapes = equalShapes,
                contextActions = contextActions,
                onDropUris = onDropUris,
                modifier = (if (LocalMicroAnimationsEnabled.current) Modifier.animateItem() else Modifier)
                    .fileRevealHighlight(item.file.absolutePath == flashingFilePath)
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
                        filtered = state.quickFilter != null || state.typeFilter != TypeFilter.ALL,
                        modifier = Modifier.browserEmptyRowModifier(centeredEmptyHeight, 12.dp, if (headerContent != null) 8.dp else 0.dp)
                            .let { if (emptyMotion) it.animateItem(
                                fadeInSpec = tween(BROWSER_EMPTY_MOTION_MILLIS),
                                fadeOutSpec = tween(BROWSER_EMPTY_MOTION_MILLIS)
                            ) else it }
                    )
                }
            }
        }
        if (centeredEmptyHeight == null) item { Spacer(Modifier.height(16.dp)) }
    }
}

/** Keep a root empty illustration centered below its ordinary lazy header,
 * without replacing the scrolling host or clipping on a small viewport. */
private fun Modifier.browserEmptyRowModifier(centeredHeight: Dp?, topPadding: Dp, headerGap: Dp): Modifier =
    if (centeredHeight == null) fillMaxWidth().padding(vertical = 48.dp)
    else fillMaxWidth().heightIn(min = (centeredHeight - topPadding - headerGap).coerceAtLeast(0.dp))
