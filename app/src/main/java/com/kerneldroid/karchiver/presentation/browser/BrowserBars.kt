@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.FluidDockSlot
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.SymbolIcon
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade

import android.os.Environment
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import androidx.compose.animation.core.snap
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.presentation.storage.deepestVolumeFor
import android.os.StatFs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val BrowserFolderTitleTag = "browser-folder-title"
internal const val SwipeSpacePositionTag = "browser-swipe-space-position"

/** A read-only, intrinsically stable position badge, independent of folder depth. */
@Composable
internal fun SwipeSpacePosition(page: Int, secondPageFraction: Float) {
    val description = stringResource(R.string.swipe_spaces_position, page, 2)
    Box(
        modifier = Modifier
            .testTag(SwipeSpacePositionTag)
            .clearAndSetSemantics { contentDescription = description }
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(50))
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        // Both labels participate in layout, avoiding width or height changes
        // even with localized digits, custom fonts or large font scales.
        for (index in 1..2) {
            Text(
                text = stringResource(R.string.swipe_spaces_position_short, index, 2),
                modifier = Modifier.alpha(if (index == 2) secondPageFraction else 1f - secondPageFraction),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
internal fun BrowserTopBar(
    current: File,
    itemCount: Int,
    canGoUp: Boolean,
    volumes: List<AppVolume> = emptyList(),
    onNavigateUp: () -> Unit,
    showMenuButton: Boolean = true,
    onOpenDrawer: () -> Unit,
    onOpenVolumes: () -> Unit = {},
    showUndoRedo: Boolean = false,
    canUndo: Boolean = false,
    canRedo: Boolean = false,
    onUndo: () -> Unit = {},
    onRedo: () -> Unit = {},
    onToggleSearch: () -> Unit,
    onOpenSort: () -> Unit,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
    showProgress: Boolean = false,
    progressFraction: Float = 0f,
    progressDeterminate: Boolean = false,
    onShowProgress: () -> Unit = {},
    position: (@Composable () -> Unit)? = null
) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent
        ),
        title = {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .combinedClickable(onClick = onOpenVolumes)
                    .padding(end = 8.dp)
            ) {
                Text(
                    text = browserFolderTitle(current, volumes, Environment.getExternalStorageDirectory(),
                        stringResource(R.string.browser_internal_storage)),
                    modifier = Modifier.testTag(BrowserFolderTitleTag),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (position != null) position()
                    Text(
                        text = pluralStringResource(R.plurals.browser_item_count, itemCount, itemCount),
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        navigationIcon = {
            when {
                canGoUp -> IconButton(onClick = onNavigateUp) {
                    Icon(AppSymbols.ArrowBack, stringResource(R.string.browser_up))
                }
                showMenuButton -> IconButton(onClick = onOpenDrawer) {
                    Icon(AppSymbols.Menu, stringResource(R.string.browser_menu))
                }
            }
        },
        actions = {
            if (showProgress) {
                val showProgressDescription = stringResource(R.string.browser_show_progress)
                IconButton(
                    onClick = onShowProgress,
                    modifier = Modifier.semantics { contentDescription = showProgressDescription }
                ) {
                    if (progressDeterminate) {
                        CircularProgressIndicator(
                            progress = { progressFraction },
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = showUndoRedo && (canUndo || canRedo),
                enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    scaleIn(initialScale = 0.88f, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    scaleOut(targetScale = 0.88f, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec())
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.padding(end = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(enabled = canUndo, onClick = onUndo),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                AppSymbols.Undo,
                                stringResource(R.string.action_undo),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (canUndo) 1f else 0.38f)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(enabled = canRedo, onClick = onRedo),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                AppSymbols.Redo,
                                stringResource(R.string.action_redo),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (canRedo) 1f else 0.38f)
                            )
                        }
                    }
                }
            }
            if (onRefresh != null) {
                val label = stringResource(R.string.browser_refresh_folder)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                    tooltip = { PlainTooltip { Text(label) } },
                    state = rememberTooltipState()
                ) {
                    IconButton(onClick = onRefresh, enabled = refreshEnabled) {
                        Icon(AppSymbols.Refresh, label)
                    }
                }
            }
            IconButton(onClick = onToggleSearch) { Icon(AppSymbols.Search, stringResource(R.string.action_search)) }
            IconButton(onClick = onOpenSort) { Icon(AppSymbols.SortByAlpha, stringResource(R.string.browser_sort_and_view)) }
        }
    )
}

@Composable
internal fun SelectionTopBar(
    count: Int,
    allSelected: Boolean,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    selectedSizeBytes: Long? = 0L,
    selectedSizeCalculating: Boolean = false,
    selectedSizePartial: Boolean = false,
    selectedSizeLimited: Boolean = false,
    onInvertSelection: (() -> Unit)? = null,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets
) {
    TopAppBar(
        windowInsets = windowInsets,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent
        ),
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(AppSymbols.Close, stringResource(R.string.action_cancel)) }
        },
        title = {
            Column {
                AnimatedContent(
                    targetState = count,
                    transitionSpec = {
                        val dir = if (targetState > initialState) 1 else -1
                        (fadeIn(KArchiverMotion.fastFade) + slideInVertically(KArchiverMotion.snappySpatial) { dir * it / 2 }) togetherWith
                            (fadeOut(KArchiverMotion.fastFade) + slideOutVertically(KArchiverMotion.snappySpatial) { -dir * it / 2 })
                    },
                    label = "selectedCount"
                ) { n ->
                    Text(stringResource(R.string.browser_selected_count, n), style = MaterialTheme.typography.titleLarge)
                }
                val sizeLabel = when {
                    selectedSizeCalculating && selectedSizeBytes != null && selectedSizeBytes > 0L ->
                        stringResource(R.string.browser_pull_size_at_least, formatBytes(selectedSizeBytes))
                    selectedSizeCalculating ->
                        stringResource(R.string.browser_pull_folder_size_calculating)
                    selectedSizePartial && selectedSizeBytes != null && selectedSizeBytes > 0L ->
                        stringResource(R.string.browser_pull_size_at_least, formatBytes(selectedSizeBytes)) +
                            " · " + stringResource(if (selectedSizeLimited) R.string.browser_pull_size_limited
                                else R.string.browser_pull_size_partial)
                    selectedSizeLimited ->
                        stringResource(R.string.browser_pull_size_limited)
                    selectedSizeBytes == null || selectedSizePartial ->
                        stringResource(R.string.browser_pull_size_unknown)
                    selectedSizeBytes >= 0L ->
                        formatBytes(selectedSizeBytes)
                    else -> null
                }
                val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
                AnimatedContent(
                    targetState = BrowserSizeCaption(sizeLabel, selectedSizeCalculating),
                    contentKey = { it.motionKey },
                    transitionSpec = {
                        (if (motion) fadeIn(tween(BROWSER_EMPTY_MOTION_MILLIS)) else EnterTransition.None) togetherWith
                            (if (motion) fadeOut(tween(BROWSER_EMPTY_MOTION_MILLIS)) else ExitTransition.None) using
                            SizeTransform(clip = true) { _, _ ->
                                if (motion) tween(BROWSER_EMPTY_MOTION_MILLIS) else snap()
                            }
                    },
                    label = "selectedSizeCaption"
                ) { caption ->
                    caption.text?.let { text ->
                        Text(
                            text = text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        actions = {
            if (onInvertSelection != null) {
                IconButton(onClick = onInvertSelection) {
                    Icon(AppSymbols.Contrast, stringResource(R.string.browser_invert_selection))
                }
            }
            IconButton(onClick = onSelectAll) {
                if (allSelected) {
                    Icon(AppSymbols.Deselect, stringResource(R.string.browser_deselect_all))
                } else {
                    Icon(AppSymbols.SelectAll, stringResource(R.string.action_select_all))
                }
            }
        }
    )
}

@Composable
internal fun Breadcrumbs(
    current: File,
    volumes: List<AppVolume> = emptyList(),
    systemBrowsing: Boolean = false,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onNavigate: (File) -> Unit,
    onOpenVolumes: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val systemLabel = stringResource(R.string.browser_system)
    val internalStorageLabel = stringResource(R.string.browser_internal_storage)
    val segments = remember(current, volumes, systemBrowsing, systemLabel, internalStorageLabel) {
        ancestorsOf(current, volumes, systemBrowsing, systemLabel, internalStorageLabel)
    }
    val visible = segments.size > 1
    val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    // Keep the outgoing labels only for the bounded exit. The hidden row must
    // never trigger navigation/favorite actions for the newly selected root.
    var lastVisibleSegments by remember { mutableStateOf(segments) }
    var lastVisibleFavorite by remember { mutableStateOf(isFavorite) }
    SideEffect {
        if (visible) {
            lastVisibleSegments = segments
            lastVisibleFavorite = isFavorite
        }
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (motion) {
            fadeIn(tween(BROWSER_EMPTY_MOTION_MILLIS)) +
                expandVertically(tween(BROWSER_EMPTY_MOTION_MILLIS), expandFrom = Alignment.Top)
        } else EnterTransition.None,
        exit = if (motion) {
            fadeOut(tween(BROWSER_EMPTY_MOTION_MILLIS)) +
                shrinkVertically(tween(BROWSER_EMPTY_MOTION_MILLIS), shrinkTowards = Alignment.Top)
        } else ExitTransition.None
    ) {
        val displayedSegments = if (visible) segments else lastVisibleSegments
        val displayedFavorite = if (visible) isFavorite else lastVisibleFavorite
        val scroll = rememberScrollState()
        LaunchedEffect(current.absolutePath, visible) {
            if (visible) scroll.scrollTo(scroll.maxValue)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalEdgeFade(scroll)
                    .horizontalScroll(scroll),
                verticalAlignment = Alignment.CenterVertically
            ) {
                displayedSegments.forEachIndexed { index, (file, label) ->
                    if (index > 0) {
                        Icon(
                            AppSymbols.ChevronRight, null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val isCurrent = index == displayedSegments.lastIndex
                    val isRoot = index == 0
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isCurrent) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .combinedClickable(
                                enabled = visible && (!isCurrent || isRoot),
                                onClick = {
                                    if (isRoot && !systemBrowsing) onOpenVolumes()
                                    else onNavigate(file)
                                }
                            )
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
            }
            if (onToggleFavorite != null) {
                val starTint by animateColorAsState(
                    targetValue = if (displayedFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    animationSpec = if (LocalMicroAnimationsEnabled.current) androidx.compose.animation.core.tween(160) else snap(),
                    label = "starTint"
                )
                val starScale by animateFloatAsState(
                    targetValue = if (displayedFavorite) 1.12f else 1f,
                    animationSpec = KArchiverMotion.snappyFloat,
                    label = "starScale"
                )
                IconButton(
                    onClick = onToggleFavorite,
                    enabled = visible,
                    modifier = Modifier.size(36.dp)
                ) {
                    SymbolIcon(
                        symbol = AppSymbols.Star,
                        contentDescription = stringResource(
                            if (displayedFavorite) R.string.action_remove_favorite else R.string.action_add_favorite
                        ),
                        tint = starTint,
                        filled = displayedFavorite,
                        modifier = Modifier.size(18.dp).scale(starScale)
                    )
                }
            }
        }
    }
}


@Composable
internal fun SelectionBottomBar(
    modifier: Modifier = Modifier,
    visible: Boolean,
    canExtract: Boolean,
    onCopy: (() -> Unit)?,
    onCut: () -> Unit,
    onDelete: () -> Unit,
    onCompress: () -> Unit,
    onExtract: () -> Unit,
    onShare: (() -> Unit)? = null,
    onOpenOverflow: (() -> Unit)? = null,
    overflowContent: (@Composable () -> Unit)? = null
) {
    var retainedOnCopy by remember { mutableStateOf(onCopy) }
    if (onCopy != null) retainedOnCopy = onCopy
    var retainedOnShare by remember { mutableStateOf(onShare) }
    if (onShare != null) retainedOnShare = onShare

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.45f).toInt() } +
            fadeIn(KArchiverMotion.fastFade) +
            scaleIn(initialScale = 0.95f, animationSpec = KArchiverMotion.snappyFloat),
        exit = slideOutVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.40f).toInt() } +
            fadeOut(KArchiverMotion.fastFade) +
            scaleOut(targetScale = 0.95f, animationSpec = KArchiverMotion.snappyFloat)
    ) {
        val barShape = CircleShape
        val barContainer = MaterialTheme.colorScheme.surfaceContainerLow
        val barBorder = androidx.compose.foundation.BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
        )
        // Keep generous transparent padding inside AnimatedVisibility so its offscreen alpha layer
        // during fade/scale/slide never clips the outer pill shadow halo.
        Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)) {
            Surface(
                shape = barShape,
                color = barContainer,
                shadowElevation = 10.dp,
                border = barBorder
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                    colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                        toolbarContainerColor = barContainer,
                        toolbarContentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    expandedShadowElevation = 0.dp,
                    collapsedShadowElevation = 0.dp,
                    content = {
                        FluidDockSlot(visible = onCopy != null) {
                            IconButton(
                                onClick = { retainedOnCopy?.invoke() },
                                enabled = onCopy != null
                            ) {
                                Icon(AppSymbols.ContentCopy, stringResource(R.string.action_copy))
                            }
                        }
                        IconButton(onClick = onCut) { Icon(AppSymbols.ContentCut, stringResource(R.string.action_cut)) }
                        IconButton(onClick = onDelete) {
                            Icon(AppSymbols.Delete, stringResource(R.string.action_delete), tint = MaterialTheme.colorScheme.error)
                        }
                        IconButton(onClick = onCompress) { Icon(AppSymbols.Archive, stringResource(R.string.action_compress)) }
                        FluidDockSlot(visible = onShare != null) {
                            IconButton(
                                onClick = { retainedOnShare?.invoke() },
                                enabled = onShare != null
                            ) {
                                Icon(AppSymbols.Share, stringResource(R.string.action_share))
                            }
                        }
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FluidDockSlot(visible = canExtract) {
                                FilledTonalIconButton(
                                    onClick = onExtract,
                                    enabled = canExtract,
                                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                ) {
                                    Icon(AppSymbols.FolderOpen, stringResource(R.string.action_extract))
                                }
                            }
                            if (onOpenOverflow != null) {
                                Box {
                                    IconButton(onClick = onOpenOverflow) {
                                        Icon(AppSymbols.MoreVert, stringResource(R.string.browser_more_actions))
                                    }
                                    overflowContent?.invoke()
                                }
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
internal fun ClipboardFloatingBar(
    visible: Boolean,
    count: Int,
    onPaste: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.40f).toInt() } +
            fadeIn(KArchiverMotion.fastFade) +
            scaleIn(initialScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat),
        exit = slideOutVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.35f).toInt() } +
            fadeOut(KArchiverMotion.fastFade) +
            scaleOut(targetScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat)
    ) {
        // Inner shadow-bleed padding prevents offscreen alpha layer clipping during fade/scale.
        Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 10.dp,
                border = androidx.compose.foundation.BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
                )
            ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(
                    onClick = onPaste,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Icon(AppSymbols.ContentPaste, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_paste_count, count))
                }
                IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                    Icon(AppSymbols.Close, stringResource(R.string.action_cancel), Modifier.size(18.dp))
                }
            }
            }
        }
    }
}


internal fun ancestorsOf(
    current: File,
    volumes: List<AppVolume> = emptyList(),
    systemBrowsing: Boolean = false,
    systemLabel: String,
    internalStorageLabel: String
): List<Pair<File, String>> {
    val internalRoot = Environment.getExternalStorageDirectory()
    val volumeRoot = deepestVolumeFor(current, volumes)
    val systemRoot = File("/")
    val root = if (systemBrowsing) systemRoot else (volumeRoot?.root ?: internalRoot)
    val rootLabel = if (systemBrowsing) systemLabel else (volumeRoot?.label ?: internalStorageLabel)
    val stack = ArrayDeque<File>()
    var f: File? = current
    while (f != null) {
        stack.addFirst(f)
        if (f.absolutePath == root.absolutePath) break
        if (!systemBrowsing && f.absolutePath.length < root.absolutePath.length) break
        f = f.parentFile
    }
    return stack.map { file ->
        file to when {
            file.absolutePath == root.absolutePath -> rootLabel
            volumeRoot != null && file.absolutePath == volumeRoot.root.absolutePath -> volumeRoot.label
            file.parentFile == null -> "/"
            else -> file.name
        }
    }
}

@Composable
internal fun FolderPullInfoCard(
    currentDir: File,
    items: List<FileItem>,
    folderSizeBytes: Long?,
    isCalculatingSize: Boolean,
    skipped: Int,
    limited: Boolean,
    lastMeasuredBytes: Long? = null,
    modifier: Modifier = Modifier
) {
    val (folderCount, fileCount, archiveCount) = remember(items) {
        var folders = 0
        var files = 0
        var archives = 0
        for (item in items) {
            if (item.isDirectory) {
                folders++
            } else {
                files++
                if (FormatRegistry.isArchiveFile(item.name)) archives++
            }
        }
        Triple(folders, files, archives)
    }
    val storageStats by produceState<Pair<Long, Long>?>(initialValue = null, currentDir.absolutePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val stat = StatFs(currentDir.absolutePath)
                stat.availableBytes to stat.totalBytes
            }.getOrNull()
        }
    }
    val foldersText = pluralStringResource(R.plurals.browser_pull_folders, folderCount, folderCount)
    val filesText = pluralStringResource(R.plurals.browser_pull_files, fileCount, fileCount)
    val archivesText = pluralStringResource(R.plurals.browser_pull_archives, archiveCount, archiveCount)
    val breakdownText = when {
        folderCount > 0 && fileCount > 0 -> "$foldersText · $filesText"
        folderCount == 0 && archiveCount > 0 && archiveCount < fileCount -> "$filesText · $archivesText"
        folderCount == 0 && archiveCount > 0 && archiveCount == fileCount -> archivesText
        folderCount > 0 -> foldersText
        fileCount > 0 -> filesText
        else -> stringResource(R.string.empty_folder)
    }
    val usedFraction = storageStats?.let { (freeBytes, totalBytes) ->
        if (totalBytes > 0L) ((totalBytes - freeBytes).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    } ?: 0f
    val usedPercent = (usedFraction * 100f).toInt()
    val lowSpace = storageStats?.let { (freeBytes, totalBytes) ->
        totalBytes > 0L && freeBytes < totalBytes * 0.1
    } == true

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        shadowElevation = 3.dp,
        modifier = modifier.widthIn(max = 560.dp).fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SymbolIcon(
                            symbol = AppSymbols.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            filled = true,
                            modifier = Modifier.size(16.dp)
                        )
                        if (isCalculatingSize) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.5.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        val sizeText = when {
                            (isCalculatingSize || limited || skipped > 0) && (folderSizeBytes ?: 0) > 0 ->
                                stringResource(R.string.browser_pull_size_at_least, formatBytes(requireNotNull(folderSizeBytes)))
                            isCalculatingSize && lastMeasuredBytes != null ->
                                stringResource(R.string.browser_pull_size_last_measured, formatBytes(lastMeasuredBytes))
                            isCalculatingSize -> stringResource(R.string.browser_pull_folder_size_calculating)
                            limited || skipped > 0 || folderSizeBytes == null ->
                                stringResource(R.string.browser_pull_size_unknown)
                            else -> formatBytes(folderSizeBytes)
                        }
                        Text(
                            text = sizeText,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = when {
                            limited -> stringResource(R.string.browser_pull_size_limited)
                            skipped > 0 -> stringResource(R.string.browser_pull_size_skipped, skipped)
                            else -> breakdownText
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                storageStats?.let { (freeBytes, _) ->
                    Column(
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.browser_pull_free_short, formatBytes(freeBytes)),
                            style = MaterialTheme.typography.titleSmall,
                            color = if (lowSpace) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        Text(
                            text = stringResource(R.string.library_home_percent_used, usedPercent),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (lowSpace) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
            storageStats?.let { (_, totalBytes) ->
                if (totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        color = if (lowSpace) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50))
                    )
                }
            }
        }
    }
}
