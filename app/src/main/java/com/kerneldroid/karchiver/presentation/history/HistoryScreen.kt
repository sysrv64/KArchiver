@file:OptIn(
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.history

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.data.history.HistoryEntry
import com.kerneldroid.karchiver.data.history.HistorySection
import com.kerneldroid.karchiver.data.history.HistoryTypeFilter
import com.kerneldroid.karchiver.data.history.groupHistory
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.presentation.browser.copyPath
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.SectionHeader
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.detectBarHold
import java.io.File
import kotlinx.coroutines.launch

private sealed interface HistoryRow {
    data class Header(val section: HistorySection, val count: Int) : HistoryRow
    data class Entry(val entry: HistoryEntry, val index: Int, val count: Int) : HistoryRow
}

@Composable
private fun sectionLabel(section: HistorySection): String = stringResource(
    when (section) {
        HistorySection.TODAY -> R.string.library_history_section_today
        HistorySection.YESTERDAY -> R.string.library_history_section_yesterday
        HistorySection.EARLIER -> R.string.library_history_section_earlier
    }
)

@Composable
private fun filterLabel(filter: HistoryTypeFilter): String = stringResource(
    when (filter) {
        HistoryTypeFilter.ALL -> R.string.library_history_filter_all
        HistoryTypeFilter.FOLDERS -> R.string.library_history_filter_folders
        HistoryTypeFilter.FILES -> R.string.library_history_filter_files
    }
)

private fun buildRows(sections: List<Pair<HistorySection, List<HistoryEntry>>>): List<HistoryRow> {
    val rows = mutableListOf<HistoryRow>()
    sections.forEach { (section, entries) ->
        rows += HistoryRow.Header(section, entries.size)
        entries.forEachIndexed { index, entry ->
            rows += HistoryRow.Entry(entry, index, entries.size)
        }
    }
    return rows
}

@Composable
fun HistoryScreen(
    onBack: () -> Unit,
    onOpenEntry: (HistoryEntry) -> Boolean,
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {}
) {
    val quoteCopyPath = LocalQuoteCopyPath.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val vm: HistoryViewModel = viewModel()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val hasAny by vm.hasAnyEntries.collectAsStateWithLifecycle()
    val query by vm.queryText.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val showScrollTop by remember { derivedStateOf { listState.firstVisibleItemIndex > 3 } }
    var searchActive by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var openMenu by remember { mutableStateOf<String?>(null) }

    BackHandler {
        if (searchActive) {
            searchActive = false
            vm.setQuery("")
        } else {
            onBack()
        }
    }

    val now = remember(entries) { System.currentTimeMillis() }
    val rows = remember(entries, now) { buildRows(groupHistory(entries, now)) }

    fun open(entry: HistoryEntry) {
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        if (!onOpenEntry(entry)) {
            val unavailableMessage = context.resources.getString(R.string.library_history_unavailable)
            val removeLabel = context.resources.getString(R.string.library_history_remove_action)
            scope.launch {
                val result = snackbar.showSnackbar(
                    message = unavailableMessage,
                    actionLabel = removeLabel
                )
                if (result == SnackbarResult.ActionPerformed) vm.remove(entry.path)
            }
        }
    }

    RoundedTopScaffold(
        barLifted = barLifted,
        snackbarHost = { DismissibleSnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
        floatingActionButton = {
            if (!searchActive) {
                ScrollTopButton(
                    visible = showScrollTop,
                    modifier = Modifier.navigationBarsPadding(),
                    onClick = { scope.launch { listState.animateScrollToItem(0) } }
                )
            }
        },
        topBar = {
            SearchableTopBar(
                searchActive = searchActive,
                query = query,
                onQueryChange = vm::setQuery,
                onCloseSearch = {
                    searchActive = false
                    vm.setQuery("")
                },
                placeholder = stringResource(R.string.library_history_search_hint),
                label = "historySearchBar"
            ) {
                    TopAppBar(
                        modifier = Modifier.detectBarHold {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggleBar()
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = Color.Transparent,
                            scrolledContainerColor = Color.Transparent
                        ),
                        title = { Text(stringResource(R.string.library_history_title)) },
                        navigationIcon = {
                            IconButton(onClick = onBack) {
                                Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back))
                            }
                        },
                        actions = {
                            IconButton(onClick = { searchActive = true }) {
                                Icon(AppSymbols.Search, stringResource(R.string.library_history_search_hint))
                            }
                            IconButton(onClick = { confirmClear = true }, enabled = hasAny) {
                                Icon(AppSymbols.DeleteSweep, stringResource(R.string.library_desc_clear_history))
                            }
                        }
                    )
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {

            if (rows.isEmpty()) {
                HistoryEmptyState(hasAny = hasAny)
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                ) {
                    rows.forEach { row ->
                        when (row) {
                            is HistoryRow.Header -> stickyHeader(key = "header-${row.section}") {
                                SectionLabel(sectionLabel(row.section), row.count)
                            }
                            is HistoryRow.Entry -> item(key = row.entry.path) {
                                HistoryItemRow(
                                    entry = row.entry,
                                    index = row.index,
                                    count = row.count,
                                    now = now,
                                    menuOpen = openMenu == row.entry.path,
                                    onMenuOpenChange = { open ->
                                        openMenu = if (open) row.entry.path else null
                                    },
                                    onClick = { open(row.entry) },
                                    onCopyPath = {
                                        copyPath(context, File(row.entry.path), quoteCopyPath)
                                        val copiedMessage = context.resources.getString(R.string.library_history_path_copied)
                                        scope.launch { snackbar.showSnackbar(copiedMessage) }
                                    },
                                    onRemove = { vm.remove(row.entry.path) }
                                )
                            }
                        }
                    }
                    item {
                        Spacer(Modifier.navigationBarsPadding())
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.library_history_clear_title)) },
            text = { Text(stringResource(R.string.library_history_clear_text)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmClear = false
                        vm.clear()
                        val clearedMessage = context.resources.getString(R.string.library_history_cleared)
                        scope.launch { snackbar.showSnackbar(clearedMessage) }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_history_clear_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

}

@Composable
private fun SectionLabel(title: String, count: Int) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HistoryItemRow(
    entry: HistoryEntry,
    index: Int,
    count: Int,
    now: Long,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onCopyPath: () -> Unit,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    val timeLabel = relativeTime(context, entry.lastVisitedAt, now)
    val visitsLabel = if (entry.visitCount > 1) {
        context.resources.getQuantityString(R.plurals.library_history_visits, entry.visitCount, entry.visitCount)
    } else null
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        leadingContent = {
            Icon(
                if (entry.isDirectory) AppSymbols.Folder
                else AppSymbols.InsertDriveFile,
                null
            )
        },
        supportingContent = {
            Text(
                text = entry.path,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        trailingContent = {
            Box {
                IconButton(onClick = { onMenuOpenChange(true) }) {
                    Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
                }
                DropdownMenuPopup(
                    expanded = menuOpen,
                    onDismissRequest = { onMenuOpenChange(false) }
                ) {
                    DropdownMenuGroup(
                        shapes = MenuDefaults.groupShape(index = 0, count = 1)
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_history_copy_path)) },
                            leadingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                            onClick = {
                                onMenuOpenChange(false)
                                onCopyPath()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.library_history_remove_entry),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    AppSymbols.Delete,
                                    null,
                                    Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                onMenuOpenChange(false)
                                onRemove()
                            }
                        )
                    }
                }
            }
        }
    ) {
        Column {
            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = buildString {
                    append(timeLabel)
                    if (visitsLabel != null) append(" • ").append(visitsLabel)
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
private fun HistoryEmptyState(hasAny: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (hasAny) stringResource(R.string.library_history_empty_filtered_title) else stringResource(R.string.library_history_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = if (hasAny) stringResource(R.string.library_history_empty_filtered_sub)
            else stringResource(R.string.library_history_empty_sub),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}
