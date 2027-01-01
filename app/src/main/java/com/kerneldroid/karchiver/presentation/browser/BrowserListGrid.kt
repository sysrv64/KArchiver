@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import android.content.ClipData
import android.net.Uri
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.FluidDockSlot
import com.kerneldroid.karchiver.presentation.components.FluidSelectionBadge
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.DirectoryAccessReason
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.lazy.grid.GridItemSpan
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.SearchOffVector
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Requires intentional finger movement in root/window coordinates past [touchSlopPx]
 * after long-press triggers selection mode, so layout shifts beneath a stationary finger
 * (such as collapsing breadcrumbs/top bar) do not select adjacent items.
 */
internal class DragSelectGate(private val touchSlopPx: Float) {
    private var origin: Offset? = null
    var isActive: Boolean = false
        private set

    fun recordPreTracking(rootPosition: Offset) {
        origin = rootPosition
    }

    fun onTrackingMove(rootPosition: Offset): Boolean {
        if (isActive) return true
        val start = origin ?: rootPosition.also { origin = it }
        if ((rootPosition - start).getDistance() >= touchSlopPx) {
            isActive = true
        }
        return isActive
    }
}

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

internal fun Modifier.dragSelectList(
    listState: LazyListState,
    layoutCoords: State<LayoutCoordinates?>,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(listState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        val gate = DragSelectGate(viewConfiguration.touchSlop)
        fun toRoot(local: Offset): Offset {
            val c = layoutCoords.value
            return if (c != null && c.isAttached) c.localToRoot(local) else local
        }
        gate.recordPreTracking(toRoot(down.position))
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
            if (!tracking) {
                if (longPressTick.value != tickAtDown) {
                    tracking = true
                } else {
                    gate.recordPreTracking(toRoot(change.position))
                    continue
                }
            }
            event.changes.forEach { it.consume() }
            if (!gate.onTrackingMove(toRoot(change.position))) continue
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

internal fun Modifier.dragSelectGrid(
    gridState: LazyGridState,
    layoutCoords: State<LayoutCoordinates?>,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(gridState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        val gate = DragSelectGate(viewConfiguration.touchSlop)
        fun toRoot(local: Offset): Offset {
            val c = layoutCoords.value
            return if (c != null && c.isAttached) c.localToRoot(local) else local
        }
        gate.recordPreTracking(toRoot(down.position))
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
            if (!tracking) {
                if (longPressTick.value != tickAtDown) {
                    tracking = true
                } else {
                    gate.recordPreTracking(toRoot(change.position))
                    continue
                }
            }
            event.changes.forEach { it.consume() }
            if (!gate.onTrackingMove(toRoot(change.position))) continue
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

internal data class FileContextActions(
    val onOpenOrExtract: (FileItem) -> Unit,
    val onCopy: (FileItem) -> Unit,
    val onCut: (FileItem) -> Unit,
    val onRename: (FileItem) -> Unit,
    val onCompress: (FileItem) -> Unit,
    val onProperties: (FileItem) -> Unit,
    val onDelete: (FileItem) -> Unit
)

@Composable
private fun FileContextMenu(
    item: FileItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    actions: FileContextActions
) {
    val isArchive = !item.isDirectory && FormatRegistry.isArchiveFile(item.name)
    DropdownMenuPopup(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(index = 0, count = 2)
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (isArchive) stringResource(R.string.action_extract)
                        else if (item.isDirectory) stringResource(R.string.word_folder)
                        else stringResource(R.string.action_open_with)
                    )
                },
                trailingIcon = {
                    Icon(
                        if (isArchive) AppSymbols.Archive
                        else if (item.isDirectory) AppSymbols.FolderOpen
                        else AppSymbols.OpenInNew,
                        null,
                        Modifier.size(20.dp)
                    )
                },
                onClick = { onDismiss(); actions.onOpenOrExtract(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_copy)) },
                trailingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCopy(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cut)) },
                trailingIcon = { Icon(AppSymbols.ContentCut, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCut(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_rename)) },
                trailingIcon = { Icon(AppSymbols.Edit, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onRename(item) }
            )
        }
        Spacer(Modifier.height(MenuDefaults.GroupSpacing))
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(index = 1, count = 2)
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_compress)) },
                trailingIcon = { Icon(AppSymbols.Archive, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCompress(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_properties)) },
                trailingIcon = { Icon(AppSymbols.Info, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onProperties(item) }
            )
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(R.string.action_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                },
                trailingIcon = {
                    Icon(
                        AppSymbols.Delete,
                        null,
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                },
                onClick = { onDismiss(); actions.onDelete(item) }
            )
        }
    }
}

@Composable
private fun rememberUriDropTarget(
    targetDir: File,
    onHoverChanged: (Boolean) -> Unit = {},
    onDropUris: (List<Uri>, File, () -> Unit) -> Unit
): DragAndDropTarget {
    val context = LocalContext.current
    val latestTargetDir = rememberUpdatedState(targetDir)
    val latestOnDrop = rememberUpdatedState(onDropUris)
    val latestHover = rememberUpdatedState(onHoverChanged)
    return remember(context) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                latestHover.value(true)
            }

            override fun onExited(event: DragAndDropEvent) {
                latestHover.value(false)
            }

            override fun onEnded(event: DragAndDropEvent) {
                latestHover.value(false)
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                latestHover.value(false)
                val androidEvent = event.toAndroidDragEvent()
                val clipData = androidEvent.clipData ?: return false
                val uris = buildList {
                    for (i in 0 until clipData.itemCount) {
                        clipData.getItemAt(i)?.uri?.let { add(it) }
                    }
                }
                if (uris.isEmpty()) return false
                val activity = findHostActivity(context)
                val dropPermissions = runCatching { activity?.requestDragAndDropPermissions(androidEvent) }.getOrNull()
                val release = { bestEffort { dropPermissions?.release() } }
                return try {
                    latestOnDrop.value(uris, latestTargetDir.value, release)
                    true
                } catch (_: Exception) {
                    release()
                    false
                }
            }
        }
    }
}

private tailrec fun findHostActivity(ctx: android.content.Context): android.app.Activity? = when (ctx) {
    is android.app.Activity -> ctx
    is android.content.ContextWrapper -> findHostActivity(ctx.baseContext)
    else -> null
}

private fun Modifier.desktopFileDragSource(
    context: android.content.Context,
    item: FileItem,
    enabled: Boolean
): Modifier {
    if (!enabled || item.isDirectory) {
        return this
    }
    return this.dragAndDropSource(
        transferData = {
            val uri = runCatching {
                safeFileProviderUri(context, item.file)
            }.getOrNull() ?: return@dragAndDropSource null
            DragAndDropTransferData(
                clipData = ClipData.newUri(context.contentResolver, item.name, uri),
                flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            )
        }
    )
}

/** The popup measures a point at the physical click, not the full file row/card. */
@Composable
private fun FileActionMenuHost(
    item: FileItem,
    actions: FileContextActions?,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    var expanded by remember(item.file.absolutePath) { mutableStateOf(false) }
    var click by remember(item.file.absolutePath) { mutableStateOf<IntOffset?>(null) }
    val input = if (actions == null) Modifier else Modifier
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (isFileMenuShortcut(key.keyCode, key.isShiftPressed,
                    key.isAltPressed || key.isCtrlPressed || key.isMetaPressed)) {
                // Open on key-up so the new popup does not also receive the invocation.
                if (key.action == android.view.KeyEvent.ACTION_UP && !key.isCanceled) {
                    click = null
                    expanded = true
                }
                true
            } else false
        }
        .pointerInput(item.file.absolutePath) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        val pos = (event.changes.firstOrNull { it.pressed } ?: event.changes.firstOrNull())?.position ?: continue
                        click = IntOffset(
                            pos.x.roundToInt().coerceIn(0, size.width),
                            pos.y.roundToInt().coerceIn(0, size.height)
                        )
                        expanded = true
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
    Box(modifier.then(input)) {
        content()
        if (actions != null) {
            val point = click
            // absoluteOffset is intentional: pointer coordinates aren't mirrored in RTL.
            // A keyboard invocation instead uses the logical leading edge of the focused item.
            val anchor = if (point == null) Modifier.align(Alignment.BottomStart)
                else Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { point }
            Box(anchor.size(0.dp)) {
                FileContextMenu(item, expanded, { expanded = false }, actions)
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

@Composable
internal fun ParentFolderRow(
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val compact = LocalCompactBrowserRows.current
    val title: @Composable () -> Unit = {
        Text(stringResource(R.string.browser_parent_folder_symbol),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val details: @Composable () -> Unit = {
        Text(stringResource(R.string.browser_parent_folder),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = if (compact) modifier.heightIn(min = CompactBrowserMinimumRow) else modifier,
        contentPadding = if (compact) CompactBrowserListPadding else ListItemDefaults.ContentPadding,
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
        supportingContent = if (compact) null else details,
        trailingContent = {
            Icon(
                AppSymbols.ChevronRight,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    ) {
        if (compact) Column(verticalArrangement = Arrangement.spacedBy(CompactBrowserTextGap)) {
            title()
            details()
        } else title()
    }
}

@Composable
internal fun ParentFolderCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    equalShapes: Boolean = false
) {
    val compact = LocalCompactBrowserRows.current
    val shape = RoundedCornerShape(16.dp)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = shape,
        modifier = modifier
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
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp)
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
            Box(
                modifier = Modifier
                    .size(if (compact) CompactBrowserGridIcon else 52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    AppSymbols.ArrowUpward,
                    null,
                    modifier = Modifier.size(if (compact) 24.dp else 26.dp),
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
    modifier: Modifier = Modifier,
    favorite: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onIconClick: (() -> Unit)? = null,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    contextActions: FileContextActions? = null,
    onDropUris: ((List<Uri>, File, () -> Unit) -> Unit)? = null
) {
    val context = LocalContext.current
    val compact = LocalCompactBrowserRows.current
    val quickIconSelect = LocalQuickIconSelect.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var dropHovered by remember { mutableStateOf(false) }
    val folderDropModifier = if (item.isDirectory && onDropUris != null) {
        val dropTarget = rememberUriDropTarget(
            targetDir = item.file,
            onHoverChanged = { dropHovered = it },
            onDropUris = onDropUris
        )
        Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { it.mimeTypes().isNotEmpty() },
            target = dropTarget
        )
    } else {
        Modifier
    }
    val baseContainerColor = when {
        selected -> MaterialTheme.colorScheme.primaryContainer
        dropHovered -> MaterialTheme.colorScheme.secondaryContainer
        favorite -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val targetContainerColor = if (hovered && !selected && !dropHovered) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f).compositeOver(baseContainerColor)
    } else {
        baseContainerColor
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        animationSpec = KArchiverMotion.liquidColor,
        label = "fileRowContainer"
    )
    val leadingBgColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        animationSpec = KArchiverMotion.liquidColor,
        label = "fileRowLeadingBg"
    )
    val leadingTint by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimary
        else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = KArchiverMotion.liquidColor,
        label = "fileRowLeadingTint"
    )
    val leadingShape = if (item.isDirectory) {
        CircleShape
    } else {
        val leadingRadius by animateDpAsState(
            targetValue = if (selected) 14.dp else 10.dp,
            animationSpec = KArchiverMotion.liquidCorner,
            label = "fileRowLeadingCorner"
        )
        RoundedCornerShape(leadingRadius)
    }
    val snippet = item.snippet
    val headline: @Composable () -> Unit = {
        Text(
            item.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (equalShapes) Modifier.basicMarquee(initialDelayMillis = 1200, repeatDelayMillis = 2200)
                       else Modifier
        )
    }
    val details: @Composable () -> Unit = {
        Text(snippet ?: metaText(item),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (snippet == null) 1 else 2,
            overflow = TextOverflow.Ellipsis)
    }
    FileActionMenuHost(item, contextActions, modifier) {
    SegmentedListItem(
        onClick = onClick,
        onLongClick = onLongClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = containerColor
        ),
        contentPadding = when {
            compact -> CompactBrowserListPadding
            snippet != null -> PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            else -> ListItemDefaults.ContentPadding
        },
        modifier = Modifier
            .then(if (compact) Modifier.heightIn(min = CompactBrowserMinimumRow) else Modifier)
            .hoverable(interactionSource)
            .desktopFileDragSource(
                context = context,
                item = item,
                enabled = !selected && hovered
            )
            .then(folderDropModifier),
        leadingContent = {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(leadingShape)
                        .background(leadingBgColor)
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
                        tint = leadingTint,
                        modifier = Modifier,
                        enableThumbnails = enableThumbnails
                    )
                }
            },
            supportingContent = if (compact || snippet != null) null else details,
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (favorite) {
                        Icon(
                            AppSymbols.Star, stringResource(R.string.browser_favorite),
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    if (item.isDirectory) {
                        val chevronProgress by animateFloatAsState(
                            targetValue = if (selected) 0f else 1f,
                            animationSpec = if (selected) KArchiverMotion.liquidBadgeOut else KArchiverMotion.liquidBadgeIn,
                            label = "folderChevronProgress"
                        )
                        Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                            if (chevronProgress > 0.01f) {
                                Icon(
                                    AppSymbols.ChevronRight,
                                    null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.graphicsLayer {
                                        val s = 0.6f + 0.4f * chevronProgress.coerceIn(0f, 1f)
                                        scaleX = s
                                        scaleY = s
                                        alpha = chevronProgress.coerceIn(0f, 1f)
                                    }
                                )
                            }
                            FluidSelectionBadge(
                                selected = selected,
                                contentDescription = stringResource(R.string.browser_selected),
                                size = 22.dp
                            )
                        }
                    } else {
                        FluidDockSlot(visible = selected) {
                            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                FluidSelectionBadge(
                                    selected = selected,
                                    contentDescription = stringResource(R.string.browser_selected),
                                    size = 22.dp
                                )
                            }
                        }
                    }
                }
            }
        ) {
            if (!compact && snippet == null) headline() else {
                // Measure the real text instead of reserving the two/three-line
                // token height. Keep typography, horizontal insets and the 40dp
                // leading target; the interactive list item still grows for font scale.
                Column(verticalArrangement = if (compact) Arrangement.spacedBy(CompactBrowserTextGap)
                    else Arrangement.Top) {
                    headline()
                    details()
                }
            }
        }
    }
}

@Composable
private fun FileGridCard(
    item: FileItem,
    selected: Boolean,
    modifier: Modifier = Modifier,
    favorite: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    enableThumbnails: Boolean = true,
    equalShapes: Boolean = false,
    contextActions: FileContextActions? = null,
    onDropUris: ((List<Uri>, File, () -> Unit) -> Unit)? = null
) {
    val compact = LocalCompactBrowserRows.current
    val context = LocalContext.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var dropHovered by remember { mutableStateOf(false) }
    val folderDropModifier = if (item.isDirectory && onDropUris != null) {
        val dropTarget = rememberUriDropTarget(
            targetDir = item.file,
            onHoverChanged = { dropHovered = it },
            onDropUris = onDropUris
        )
        Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { it.mimeTypes().isNotEmpty() },
            target = dropTarget
        )
    } else {
        Modifier
    }
    val baseContainerColor = when {
        selected -> MaterialTheme.colorScheme.primaryContainer
        dropHovered -> MaterialTheme.colorScheme.secondaryContainer
        favorite -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val targetContainerColor = if (hovered && !selected && !dropHovered) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f).compositeOver(baseContainerColor)
    } else {
        baseContainerColor
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        animationSpec = KArchiverMotion.liquidColor,
        label = "fileGridContainer"
    )
    val cornerRadius by animateDpAsState(
        targetValue = if (selected) 22.dp else 16.dp,
        animationSpec = KArchiverMotion.liquidCorner,
        label = "fileGridCorner"
    )
    val shape = RoundedCornerShape(cornerRadius)
    FileActionMenuHost(item, contextActions, modifier) {
    Surface(
        color = containerColor,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurface,
        tonalElevation = if (hovered && !selected) 3.dp else 0.dp,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .then(when {
                equalShapes && compact -> Modifier.heightIn(min = CompactBrowserGridMinimum)
                equalShapes -> Modifier.height(120.dp)
                else -> Modifier
            })
            .clip(shape)
            .hoverable(interactionSource)
            .desktopFileDragSource(
                context = context,
                item = item,
                enabled = !selected && hovered
            )
            .then(folderDropModifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            modifier = if (equalShapes) {
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp)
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
            Box(
                modifier = Modifier
                    .size(if (compact) CompactBrowserGridIcon else 52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                FileLeadingContent(
                    item = item,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(if (compact) 24.dp else 26.dp),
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
    FluidSelectionBadge(
        selected = selected,
        contentDescription = stringResource(R.string.browser_selected),
        size = 22.dp,
        haloBorder = true,
        modifier = Modifier.align(Alignment.TopStart).padding(7.dp)
    )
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
internal fun EmptyState(
    query: String,
    modifier: Modifier = Modifier,
    filtered: Boolean = false
) {
    if (query.isNotBlank() || filtered) {
        EmptyStateView(
            imageVector = SearchOffVector,
            title = stringResource(R.string.browser_nothing_found),
            modifier = modifier
        )
    } else {
        EmptyStateView(
            symbol = AppSymbols.FolderOpen,
            title = stringResource(R.string.empty_folder),
            filled = true,
            modifier = modifier
        )
    }
}

private fun accessIssueTitleRes(issue: DirectoryAccessIssue): Int = when (issue.reason) {
    DirectoryAccessReason.DIRECTORY_NOT_FOUND -> R.string.browser_access_not_found_title
    DirectoryAccessReason.NOT_A_DIRECTORY -> R.string.browser_access_not_dir_title
    DirectoryAccessReason.IO_ERROR -> R.string.browser_access_io_error_title
    else -> R.string.browser_access_blocked_title
}

private fun isMissingOrIoIssue(issue: DirectoryAccessIssue): Boolean =
    issue.reason == DirectoryAccessReason.DIRECTORY_NOT_FOUND ||
        issue.reason == DirectoryAccessReason.NOT_A_DIRECTORY ||
        issue.reason == DirectoryAccessReason.IO_ERROR

@Composable
private fun accessIssueReasonText(issue: DirectoryAccessIssue): String {
    val backend = issue.backendName ?: stringResource(R.string.browser_access_backend_fallback)
    return when (issue.reason) {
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
}

internal val LocalOpenElevation = androidx.compose.runtime.staticCompositionLocalOf<(String) -> Unit> { {} }

@Composable
private fun ElevationAction(issue: DirectoryAccessIssue) {
    val key = issue.highlightKey ?: return
    val open = LocalOpenElevation.current
    androidx.compose.material3.Button(onClick = { open(key) }) {
        Text(stringResource(R.string.browser_open_elevation))
    }
}

@Composable
internal fun AccessIssueBanner(
    issue: DirectoryAccessIssue,
    modifier: Modifier = Modifier
) {
    val isMissingOrIo = isMissingOrIoIssue(issue)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isMissingOrIo) {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                },
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isMissingOrIo) AppSymbols.ErrorOutline else AppSymbols.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (isMissingOrIo) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        }
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(accessIssueTitleRes(issue)),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = accessIssueReasonText(issue),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ElevationAction(issue)
            }
        }
    }
}

@Composable
internal fun AccessBlockedState(
    issue: DirectoryAccessIssue,
    modifier: Modifier = Modifier,
    inlineInList: Boolean = false,
    groupedWithParent: Boolean = false
) {
    val titleRes = accessIssueTitleRes(issue)
    val reasonText = accessIssueReasonText(issue)
    val isMissingOrIo = isMissingOrIoIssue(issue)
    val cardShape = if (groupedWithParent) {
        ListItemDefaults.segmentedShapes(index = 1, count = 2).shape
    } else {
        ListItemDefaults.segmentedShapes(index = 0, count = 1).shape
    }
    val outerModifier = if (inlineInList) modifier else modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 12.dp)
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
                ElevationAction(issue)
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
    val size = if (item.isDirectory) "" else " | ${formatBytes(item.size)}"
    val date = if (item.lastModified > 0) " | ${formatDate(item.lastModified)}" else ""
    return "$type$size$date"
}

private val dateFormat = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue() = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
}

internal fun formatDate(ms: Long): String {
    val fmt = dateFormat.get() ?: SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
    return fmt.format(Date(ms))
}

