@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.trash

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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.relativeTime
import com.kerneldroid.karchiver.data.trash.TrashEntry
import com.kerneldroid.karchiver.presentation.components.SearchableTopBar
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.ScrollTopButton
import com.kerneldroid.karchiver.presentation.components.detectBarHold
import kotlinx.coroutines.launch

@Composable
fun TrashScreen(
    onBack: () -> Unit,
    elevationMode: String = "off",
    barLifted: Boolean = false,
    onToggleBar: () -> Unit = {}
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val vm: TrashViewModel = viewModel()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val missing by vm.missing.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val hasAny by vm.hasAnyEntries.collectAsStateWithLifecycle()
    val query by vm.queryText.collectAsStateWithLifecycle()
    var searchActive by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val showScrollTop by remember { derivedStateOf { listState.firstVisibleItemIndex > 3 } }
    var confirmEmpty by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<TrashEntry?>(null) }

    val now = remember(entries) { System.currentTimeMillis() }
    val totalSize = remember(entries) { entries.sumOf { it.size } }

    BackHandler {
        if (searchActive) {
            searchActive = false
            vm.setQuery("")
        } else {
            onBack()
        }
    }

    fun restore(entry: TrashEntry) {
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        vm.restore(entry, elevationMode) { result ->
            result.fold(
                onSuccess = { name ->
                    val message = if (name == entry.name) context.resources.getString(R.string.library_trash_restored, entry.name)
                    else context.resources.getString(R.string.library_trash_restored_as, name)
                    scope.launch {
                        snackbar.showSnackbar(message)
                    }
                },
                onFailure = { e ->
                    val message = e.message ?: context.resources.getString(R.string.library_trash_restore_failed)
                    scope.launch { snackbar.showSnackbar(message) }
                }
            )
        }
    }

    fun deleteForever(entry: TrashEntry) {
        vm.deleteForever(entry, elevationMode) { result ->
            val message = result.fold(
                onSuccess = { context.resources.getString(R.string.library_trash_deleted) },
                onFailure = { e -> e.message ?: context.resources.getString(R.string.library_trash_delete_failed) }
            )
            scope.launch {
                snackbar.showSnackbar(message)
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
                placeholder = stringResource(R.string.library_trash_search_hint),
                label = "trashSearchBar"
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
                        title = { Text(stringResource(R.string.library_trash_title)) },
                        navigationIcon = {
                            IconButton(onClick = onBack) {
                                Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back))
                            }
                        },
                        actions = {
                            IconButton(onClick = { searchActive = true }) {
                                Icon(AppSymbols.Search, stringResource(R.string.library_trash_search_hint))
                            }
                            IconButton(
                                onClick = { confirmEmpty = true },
                                enabled = entries.isNotEmpty() && !busy
                            ) {
                                Icon(AppSymbols.DeleteSweep, stringResource(R.string.library_desc_empty_trash))
                            }
                        }
                    )
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (entries.isEmpty()) {
                TrashEmptyState(hasAny = hasAny)
            } else {
                val summaryText = buildString {
                    append(context.resources.getQuantityString(R.plurals.library_trash_count, entries.size, entries.size))
                    if (totalSize > 0) append(" • ").append(formatBytes(totalSize))
                }
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 4.dp)
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                ) {
                    itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                        TrashItemRow(
                            entry = entry,
                            index = index,
                            count = entries.size,
                            now = now,
                            missing = missing.contains(entry.id),
                            enabled = !busy,
                            onRestore = { restore(entry) },
                            onDelete = { pendingDelete = entry }
                        )
                    }
                    item {
                        Spacer(Modifier.navigationBarsPadding())
                    }
                }
            }
        }
    }

    if (confirmEmpty) {
        val emptyText = context.resources.getQuantityString(R.plurals.library_trash_empty_text, entries.size, entries.size)
        AlertDialog(
            onDismissRequest = { confirmEmpty = false },
            title = { Text(stringResource(R.string.library_trash_empty_title)) },
            text = {
                Text(emptyText)
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmEmpty = false
                        vm.empty(elevationMode) { result ->
                            val message = result.fold(
                                onSuccess = { context.resources.getString(R.string.library_trash_emptied) },
                                onFailure = { e -> e.message ?: context.resources.getString(R.string.library_trash_empty_failed) }
                            )
                            scope.launch {
                                snackbar.showSnackbar(message)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_trash_empty_confirm_all))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmEmpty = false }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.library_trash_delete_title)) },
            text = { Text(stringResource(R.string.library_trash_delete_text, entry.name)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDelete = null
                        deleteForever(entry)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.library_trash_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.library_action_cancel)) }
            }
        )
    }

}

@Composable
private fun TrashItemRow(
    entry: TrashEntry,
    index: Int,
    count: Int,
    now: Long,
    missing: Boolean,
    enabled: Boolean,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val timeLabel = relativeTime(context, entry.deletedAt, now)
    val missingLabel = stringResource(R.string.library_trash_missing)
    SegmentedListItem(
        onClick = {},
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
                text = entry.originalPath,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        trailingContent = {
            var menuOpen by remember(entry.id) { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }, enabled = enabled) {
                    Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
                }
                DropdownMenuPopup(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    DropdownMenuGroup(
                        shapes = MenuDefaults.groupShape(index = 0, count = 1)
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_desc_restore)) },
                            leadingIcon = { Icon(AppSymbols.Restore, null, Modifier.size(20.dp)) },
                            enabled = enabled && !missing,
                            onClick = {
                                menuOpen = false
                                onRestore()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.library_desc_delete_forever),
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
                            enabled = enabled,
                            onClick = {
                                menuOpen = false
                                onDelete()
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
                    if (missing) append(missingLabel).append(" • ")
                    if (!entry.isDirectory) append(formatBytes(entry.size)).append(" • ")
                    append(timeLabel)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (missing) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TrashEmptyState(hasAny: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (hasAny) stringResource(R.string.library_trash_empty_filtered_title)
            else stringResource(R.string.library_trash_empty_state_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = if (hasAny) stringResource(R.string.library_trash_empty_filtered_sub)
            else stringResource(R.string.library_trash_empty_state_sub),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}
