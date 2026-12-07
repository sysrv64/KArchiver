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
import androidx.compose.animation.core.snap
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileItem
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

@Composable
internal fun BrowserTopBar(
    current: File,
    itemCount: Int,
    canGoUp: Boolean,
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
    showProgress: Boolean = false,
    progressFraction: Float = 0f,
    progressDeterminate: Boolean = false,
    onShowProgress: () -> Unit = {}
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
                    text = current.name.ifEmpty { "/" },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = pluralStringResource(R.plurals.browser_item_count, itemCount, itemCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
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
    selectedSizeBytes: Long = 0L,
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
                if (selectedSizeBytes > 0L) {
                    Text(
                        text = formatBytes(selectedSizeBytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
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
    onOpenVolumes: () -> Unit = {}
) {
    val systemLabel = stringResource(R.string.browser_system)
    val internalStorageLabel = stringResource(R.string.browser_internal_storage)
    val segments = remember(current, volumes, systemBrowsing, systemLabel, internalStorageLabel) {
        ancestorsOf(current, volumes, systemBrowsing, systemLabel, internalStorageLabel)
    }
    if (segments.size <= 1) return
    val scroll = rememberScrollState()
    LaunchedEffect(current.absolutePath) { scroll.scrollTo(scroll.maxValue) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
    Row(
        modifier = Modifier
            .weight(1f)
            .horizontalScroll(scroll),
        verticalAlignment = Alignment.CenterVertically
    ) {
        segments.forEachIndexed { index, (file, label) ->
            if (index > 0) {
                Icon(
                    AppSymbols.ChevronRight, null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val isCurrent = index == segments.lastIndex
            val isRoot = index == 0
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (isCurrent) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .combinedClickable(
                        enabled = !isCurrent || isRoot,
                        onClick = { if (isRoot && !systemBrowsing) onOpenVolumes() else onNavigate(file) }
                    )
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
        }
    }
    if (onToggleFavorite != null) {
        val starTint by animateColorAsState(
            targetValue = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            animationSpec = if (LocalMicroAnimationsEnabled.current) androidx.compose.animation.core.tween(160) else snap(),
            label = "starTint"
        )
        val starScale by animateFloatAsState(
            targetValue = if (isFavorite) 1.12f else 1f,
            animationSpec = KArchiverMotion.snappyFloat,
            label = "starScale"
        )
        IconButton(
            onClick = onToggleFavorite,
            modifier = Modifier.size(36.dp)
        ) {
            SymbolIcon(
                symbol = AppSymbols.Star,
                contentDescription = stringResource(
                    if (isFavorite) R.string.action_remove_favorite else R.string.action_add_favorite
                ),
                tint = starTint,
                filled = isFavorite,
                modifier = Modifier.size(18.dp).scale(starScale)
            )
        }
    }
    }
}


@Composable
internal fun SelectionBottomBar(
    modifier: Modifier = Modifier,
    visible: Boolean,
    canExtract: Boolean,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onDelete: () -> Unit,
    onCompress: () -> Unit,
    onExtract: () -> Unit,
    onOpenOverflow: (() -> Unit)? = null,
    overflowContent: (@Composable () -> Unit)? = null
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.75f).toInt() } +
            fadeIn(KArchiverMotion.fastFade) +
            scaleIn(initialScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat),
        exit = slideOutVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.75f).toInt() } +
            fadeOut(KArchiverMotion.fastFade) +
            scaleOut(targetScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat)
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                toolbarContentColor = MaterialTheme.colorScheme.onSurface
            ),
            expandedShadowElevation = 6.dp,
            collapsedShadowElevation = 6.dp,
            content = {
                IconButton(onClick = onCopy) { Icon(AppSymbols.ContentCopy, stringResource(R.string.action_copy)) }
                IconButton(onClick = onCut) { Icon(AppSymbols.ContentCut, stringResource(R.string.action_cut)) }
                IconButton(onClick = onDelete) {
                    Icon(AppSymbols.Delete, stringResource(R.string.action_delete), tint = MaterialTheme.colorScheme.error)
                }
                IconButton(onClick = onCompress) { Icon(AppSymbols.Archive, stringResource(R.string.action_compress)) }
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnimatedVisibility(
                        visible = canExtract,
                        enter = fadeIn(KArchiverMotion.fastFade) +
                            scaleIn(initialScale = 0.8f, animationSpec = KArchiverMotion.snappyFloat) +
                            expandHorizontally(animationSpec = if (LocalMicroAnimationsEnabled.current) androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMedium, dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy) else snap()),
                        exit = fadeOut(KArchiverMotion.fastFade) +
                            scaleOut(targetScale = 0.8f, animationSpec = KArchiverMotion.snappyFloat) +
                            shrinkHorizontally(animationSpec = if (LocalMicroAnimationsEnabled.current) androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMedium, dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy) else snap())
                    ) {
                        FilledTonalIconButton(
                            onClick = onExtract,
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
        enter = slideInVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.75f).toInt() } +
            fadeIn(KArchiverMotion.fastFade) +
            scaleIn(initialScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat),
        exit = slideOutVertically(animationSpec = KArchiverMotion.snappySpatial) { (it * 0.75f).toInt() } +
            fadeOut(KArchiverMotion.fastFade) +
            scaleOut(targetScale = 0.94f, animationSpec = KArchiverMotion.snappyFloat)
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 4.dp,
            shadowElevation = 6.dp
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
    modifier: Modifier = Modifier
) {
    val folderCount = remember(items) { items.count { it.isDirectory } }
    val fileCount = remember(items) { items.count { !it.isDirectory } }
    val storageStats by produceState<Pair<Long, Long>?>(initialValue = null, currentDir.absolutePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val stat = StatFs(currentDir.absolutePath)
                stat.availableBytes to stat.totalBytes
            }.getOrNull()
        }
    }
    val folderLabel = currentDir.name.ifEmpty { currentDir.absolutePath }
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
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                SymbolIcon(
                    symbol = AppSymbols.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    filled = true,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = folderLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(R.string.browser_pull_counts, folderCount, fileCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                storageStats?.let { (freeBytes, totalBytes) ->
                    Text(
                        text = stringResource(
                            R.string.browser_pull_free_space,
                            formatBytes(freeBytes),
                            formatBytes(totalBytes)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isCalculatingSize) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(11.dp),
                            strokeWidth = 1.5.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.browser_pull_folder_size_calculating),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                } else if (folderSizeBytes == null) {
                    Text(
                        text = stringResource(R.string.browser_pull_folder_size, "—"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                } else {
                    Text(
                        text = stringResource(R.string.browser_pull_folder_size, formatBytes(folderSizeBytes)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                }
            }
            storageStats?.let { (freeBytes, totalBytes) ->
                if (totalBytes > 0L) {
                    val usedFraction = ((totalBytes - freeBytes).toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(50)),
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                }
            }
        }
    }
}
