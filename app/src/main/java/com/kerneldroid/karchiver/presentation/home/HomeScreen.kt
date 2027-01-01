package com.kerneldroid.karchiver.presentation.home

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.browser.FolderIcon
import com.kerneldroid.karchiver.presentation.components.Icon

import android.os.Environment
import android.os.StatFs
import android.widget.Toast
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserListPadding
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserMinimumRow
import com.kerneldroid.karchiver.presentation.browser.CompactBrowserTextGap
import com.kerneldroid.karchiver.presentation.browser.LocalCompactBrowserRows
import androidx.compose.material3.carousel.HorizontalUncontainedCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.VolumeStats
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.loadVolumeStats
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class HomeEntry(val titleRes: Int, val path: String)

private val StorageCardHeight = 168.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onOpenPath: (String) -> Unit,
    onOpenDrawer: () -> Unit,
    onBack: () -> Unit,
    recentFolders: List<String> = emptyList(),
    appVolumes: List<AppVolume> = emptyList(),
    historyEnabled: Boolean = true,
    onOpenHistory: () -> Unit = {},
    barLifted: Boolean = false,

    showMenuButton: Boolean = true,
    hideMissingHomeFolders: Boolean? = false,
    onHideMissingHomeFolders: () -> Unit = {}
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val root = remember { Environment.getExternalStorageDirectory() }
    val entries = remember(root) { homeEntries(root) }
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    val states by produceState(initialValue = emptyMap<HomeEntry, QuickFolderState>(), entries, refresh, appVolumes) {
        value = withContext(Dispatchers.IO) { entries.associateWith { quickFolderState(root, File(it.path)) } }
    }
    val available = entries.filter { states[it] == QuickFolderState.AVAILABLE }
    val missing = entries.filter { states[it] == QuickFolderState.MISSING }
    var offerHandled by rememberSaveable { mutableStateOf(false) }
    var openOffer by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    if (missing.isNotEmpty() && !busy && (openOffer || (hideMissingHomeFolders == false && !offerHandled))) {
        fun dismissOffer() {
            offerHandled = true
            openOffer = false
        }
        AlertDialog(
            onDismissRequest = ::dismissOffer,
            title = { Text(stringResource(R.string.library_home_missing_folders)) },
            text = { Text(stringResource(
                R.string.library_home_missing_folders_prompt,
                missing.joinToString(", ") { File(it.path).name }
            )) },
            confirmButton = {
                TextButton(onClick = {
                    // Freeze the exact set the user saw; a rescan must not expand consent.
                    val confirmed = missing.toList()
                    dismissOffer()
                    busy = true
                    scope.launch {
                        try {
                            val failed = withContext(Dispatchers.IO) {
                                confirmed.filterNot { createQuickFolder(root, File(it.path)) }
                            }
                            if (failed.isNotEmpty()) Toast.makeText(context, resources.getString(
                                R.string.library_home_create_failed, failed.joinToString(", ") { File(it.path).name }
                            ), Toast.LENGTH_LONG).show()
                        } finally {
                            busy = false
                            refresh++
                        }
                    }
                }) { Text(stringResource(R.string.library_home_create_folders)) }
            },
            dismissButton = {
                TextButton(onClick = { dismissOffer(); onHideMissingHomeFolders() }) {
                    Text(stringResource(R.string.library_home_hide_missing))
                }
            }
        )
    }
    val recents by produceState(initialValue = emptyList<String>(), recentFolders, historyEnabled) {
        value = withContext(Dispatchers.IO) {
            recentFolders.filter { File(it).isDirectory }.take(if (historyEnabled) 3 else 5)
        }
    }
    val volumes by produceState(initialValue = emptyList<VolumeStats>(), context) {
        value = withContext(Dispatchers.IO) { loadVolumeStats(context.applicationContext) }
    }
    val extraVolumeStats by produceState(initialValue = emptyMap<String, VolumeStats>(), appVolumes) {
        value = withContext(Dispatchers.IO) {
            appVolumes.mapNotNull { volume ->
                statOfVolume(volume.label, volume.root)?.let { it.path to it }
            }.toMap()
        }
    }
    val kindByPath = remember(appVolumes) {
        appVolumes.associate { it.root.absolutePath to it.kind }
    }
    val appVolumeByPath = remember(appVolumes) {
        appVolumes.associateBy { it.root.absolutePath }
    }
    val mergedVolumes = remember(volumes, appVolumes, extraVolumeStats, kindByPath, appVolumeByPath) {
        val normalizedVolumes = volumes.map { stat ->
            val matched = appVolumeByPath[stat.path]
            if (matched != null && matched.label.isNotBlank()) {
                stat.copy(label = matched.label)
            } else {
                stat
            }
        }
        val known = normalizedVolumes.map { it.path }.toSet()
        val extras = appVolumes
            .filter { it.root.absolutePath !in known }
            .mapNotNull { extraVolumeStats[it.root.absolutePath] }
        (normalizedVolumes + extras).sortedBy { kindRank(kindByPath[it.path]) }
    }

    RoundedTopScaffold(
        barLifted = barLifted,
        topBar = {
            TopAppBar(

                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                title = { Text(stringResource(R.string.library_home_title)) },
                navigationIcon = {
                    if (showMenuButton) {
                        IconButton(onClick = onOpenDrawer) {
                            Icon(AppSymbols.Menu, stringResource(R.string.library_desc_menu))
                        }
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SectionHeader(stringResource(R.string.library_home_storage))
            }
            item {
                StorageCarousel(
                    volumes = mergedVolumes,
                    kindByPath = kindByPath,
                    onOpenPath = onOpenPath
                )
            }
            item {
                if (historyEnabled) {
                    ClickableSectionHeader(title = stringResource(R.string.library_home_recent_folders), onClick = onOpenHistory)
                } else {
                    SectionHeader(stringResource(R.string.library_home_recent_folders))
                }
            }
            if (recents.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.library_home_recents_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            } else {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        val compact = LocalCompactBrowserRows.current
                        recents.forEachIndexed { index, path ->
                            val file = File(path)
                            val name = folderLabel(file)
                            SegmentedListItem(
                                onClick = { onOpenPath(path) },
                                shapes = ListItemDefaults.segmentedShapes(index = index, count = recents.size),
                                colors = ListItemDefaults.segmentedColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ),
                                modifier = if (compact) Modifier.heightIn(min = CompactBrowserMinimumRow) else Modifier,
                                contentPadding = if (compact) CompactBrowserListPadding else ListItemDefaults.ContentPadding,
                                leadingContent = { FolderIcon(file.name) },
                                supportingContent = if (compact) null else {
                                    {
                                        Text(
                                            file.parent ?: path,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                trailingContent = { Icon(AppSymbols.ChevronRight, null) }
                            ) {
                                if (compact) Column(verticalArrangement = Arrangement.spacedBy(CompactBrowserTextGap)) {
                                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        file.parent ?: path,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            item {
                SectionHeader(stringResource(R.string.library_home_quick_access))
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    val compact = LocalCompactBrowserRows.current
                    available.forEachIndexed { index, entry ->
                        SegmentedListItem(
                            onClick = {
                                scope.launch {
                                    // A folder may have been moved or deleted since the Home snapshot.
                                    when (withContext(Dispatchers.IO) { quickFolderState(root, File(entry.path)) }) {
                                        QuickFolderState.AVAILABLE -> onOpenPath(entry.path)
                                        QuickFolderState.MISSING -> { openOffer = true; refresh++ }
                                        QuickFolderState.UNAVAILABLE -> {
                                            refresh++
                                            Toast.makeText(context, R.string.library_history_unavailable, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            },
                            shapes = ListItemDefaults.segmentedShapes(index = index, count = available.size),
                            colors = ListItemDefaults.segmentedColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            ),
                            modifier = if (compact) Modifier.heightIn(min = CompactBrowserMinimumRow) else Modifier,
                            contentPadding = if (compact) CompactBrowserListPadding else ListItemDefaults.ContentPadding,
                            leadingContent = { FolderIcon(File(entry.path).name) },
                            trailingContent = { Icon(AppSymbols.ChevronRight, null) }
                        ) {
                            Text(stringResource(entry.titleRes))
                        }
                    }
                    if (missing.isNotEmpty() && !busy) {
                        TextButton(onClick = { openOffer = true }) {
                            Text(stringResource(R.string.library_home_manage_missing))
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

@Composable
private fun folderLabel(file: File): String {
    if (file.absolutePath == Environment.getExternalStorageDirectory().absolutePath) {
        return stringResource(R.string.library_home_internal_storage)
    }
    return file.name.ifEmpty { file.absolutePath }
}

private fun kindRank(kind: VolumeKind?): Int = when (kind) {
    VolumeKind.INTERNAL, null -> 0
    VolumeKind.SD_CARD -> 1
    VolumeKind.USB -> 2
}

private fun statOfVolume(label: String, root: File): VolumeStats? {    return try {
        if (!root.exists()) return null
        val stat = StatFs(root.absolutePath)
        VolumeStats(label, root.absolutePath, stat.availableBytes, stat.totalBytes)
    } catch (_: Exception) {
        VolumeStats(label, root.absolutePath, 0L, 0L)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StorageCarousel(
    volumes: List<VolumeStats>,
    kindByPath: Map<String, VolumeKind>,
    onOpenPath: (String) -> Unit
) {
    if (volumes.isEmpty()) return
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val cardWidth = maxWidth
        val state = rememberCarouselState { volumes.size }
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            HorizontalUncontainedCarousel(
                state = state,
                itemWidth = cardWidth,
                itemSpacing = 0.dp,
                contentPadding = PaddingValues(0.dp),
                userScrollEnabled = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(StorageCardHeight)
            ) { index ->
                val stats = volumes[index]
                StorageCard(
                    stats = stats,
                    kind = kindByPath[stats.path] ?: VolumeKind.INTERNAL,
                    onClick = { onOpenPath(stats.path) },
                    modifier = Modifier.fillMaxSize()
                )
            }
            if (volumes.size > 1) {
                CarouselIndicator(
                    count = volumes.size,
                    current = state.currentItem,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun CarouselIndicator(count: Int, current: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(count) { index ->
            val selected = index == current
            val dotSize by animateDpAsState(
                targetValue = if (selected) 8.dp else 6.dp,
                animationSpec = if (LocalMicroAnimationsEnabled.current) androidx.compose.animation.core.spring() else snap(),
                label = "carouselDot"
            )
            Box(
                modifier = Modifier
                    .size(dotSize)
                    .background(
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        shape = CircleShape
                    )
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StorageCard(
    stats: VolumeStats,
    kind: VolumeKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress by animateFloatAsState(
        targetValue = stats.usedFraction,
        animationSpec = if (LocalMicroAnimationsEnabled.current) ProgressIndicatorDefaults.ProgressAnimationSpec else snap(),
        label = "storageProgress"
    )
    val lowSpace = stats.totalBytes > 0 && stats.freeBytes < stats.totalBytes * 0.1
    val progressColor = if (lowSpace) MaterialTheme.colorScheme.error
    else MaterialTheme.colorScheme.primary
    val icon = when (kind) {
        VolumeKind.USB -> AppSymbols.Usb
        VolumeKind.SD_CARD -> AppSymbols.SdStorage
        VolumeKind.INTERNAL -> AppSymbols.Save
    }

    Card(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = modifier
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Icon(
                icon,
                null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(160.dp)
                    .offset(y = 30.dp)
                    .alpha(0.2f)
            )
            Row(
                modifier = Modifier.padding(20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                CircularWavyProgressIndicator(
                    progress = { progress },
                    color = progressColor,
                    trackColor = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.4f),
                    wavelength = 25.dp,
                    modifier = Modifier.size(104.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column {
                        Text(
                            text = stats.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = stringResource(
                                R.string.library_home_free_of,
                                formatBytes(stats.freeBytes),
                                formatBytes(stats.totalBytes)
                            ),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatBadge(
                            text = stringResource(R.string.library_home_percent_used, (stats.usedFraction * 100).toInt()),
                            containerColor = progressColor,
                            contentColor = if (lowSpace) MaterialTheme.colorScheme.onError
                            else MaterialTheme.colorScheme.onPrimary
                        )
                        StatBadge(
                            text = stringResource(R.string.library_home_used_size, formatBytes(stats.usedBytes)),
                            containerColor = MaterialTheme.colorScheme.tertiary,
                            contentColor = MaterialTheme.colorScheme.onTertiary
                        )
                    }
                    if (lowSpace) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                AppSymbols.Warning, null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                stringResource(R.string.library_home_low_space),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatBadge(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        contentColor = contentColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun ClickableSectionHeader(title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        Icon(
            AppSymbols.ChevronRight,
            null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)
    )
}

private fun homeEntries(root: File): List<HomeEntry> {
    fun publicDir(type: String, titleRes: Int): HomeEntry =
        HomeEntry(titleRes, Environment.getExternalStoragePublicDirectory(type).absolutePath)

    return listOf(
        HomeEntry(R.string.library_home_internal_storage, root.absolutePath),
        publicDir(Environment.DIRECTORY_DOWNLOADS, R.string.library_home_downloads),
        publicDir(Environment.DIRECTORY_DOCUMENTS, R.string.library_home_documents),
        publicDir(Environment.DIRECTORY_PICTURES, R.string.library_home_pictures),
        publicDir(Environment.DIRECTORY_MUSIC, R.string.library_home_music),
        publicDir(Environment.DIRECTORY_MOVIES, R.string.library_home_movies)
    )
}
