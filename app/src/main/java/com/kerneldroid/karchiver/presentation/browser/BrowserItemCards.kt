@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.FluidDockSlot
import com.kerneldroid.karchiver.presentation.components.FluidSelectionBadge
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileItem
import androidx.compose.ui.text.style.TextAlign
import com.kerneldroid.karchiver.data.formatBytes
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
internal fun FileGridCard(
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
