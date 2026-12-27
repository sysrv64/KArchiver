package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.kerneldroid.karchiver.data.BrowserQuickFilter
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import kotlinx.coroutines.flow.collect

internal data class BrowserScrollScope(val folder: String, val query: String)
internal data class BrowserScrollContext(
    val scope: BrowserScrollScope,
    val layout: BrowserScrollLayout,
    val type: TypeFilter,
    val quick: BrowserQuickFilter?,
    val sort: SortBy,
    val ascending: Boolean,
    val foldersFirst: Boolean,
    val hideHidden: Boolean,
    val compactRows: Boolean,
    val hasHeader: Boolean,
    val hasParent: Boolean,
)

internal class BrowserScrollMemory {
    var active: BrowserScrollContext? = null
    private val records = LinkedHashMap<BrowserScrollScope, BrowserScrollAnchor>(24, 0.75f, true)
    fun anchor(scope: BrowserScrollScope) = records[scope]
    fun record(scope: BrowserScrollScope, anchor: BrowserScrollAnchor) {
        records[scope] = anchor
        if (records.size > 24) records.remove(records.keys.first())
    }
    fun clear() { records.clear(); active = null }
}

private data class VisibleBrowserRow(val key: Any?, val lazyIndex: Int, val offset: Int)

/** Restore only at a folder/filter/layout boundary, never fighting a user's ongoing scroll
 * or a sequence of progressive Sift snapshots. Lazy item keys handle ordinary live insertions. */
@Composable
internal fun KeepBrowserScrollAnchor(
    enabled: Boolean,
    state: BrowserUiState,
    expanded: Boolean,
    hasHeader: Boolean,
    hasParent: Boolean,
    list: LazyListState,
    grid: LazyGridState,
    tablet: LazyGridState,
    memory: BrowserScrollMemory = remember { BrowserScrollMemory() },
) {
    val paths = remember(state.items) { state.items.map { it.file.absolutePath } }
    val layout = when {
        state.viewMode != ViewMode.LIST -> BrowserScrollLayout.TILE_GRID
        expanded -> BrowserScrollLayout.TABLET_LIST
        else -> BrowserScrollLayout.LIST
    }
    val scope = BrowserScrollScope(state.currentDir.absolutePath, state.query)
    val context = BrowserScrollContext(scope, layout, state.typeFilter, state.quickFilter, state.sortBy,
        state.ascending, state.foldersFirst, state.hideHidden, LocalCompactBrowserRows.current, hasHeader, hasParent)
    val prefix = browserFileRowPrefix(hasHeader, hasParent)
    // A normal refresh temporarily displays the old dataset; a deep search publishes valid partial rows.
    val ready = !state.isLoading || (state.searchDeep && state.searchPhase != null && paths.isNotEmpty())
    val explicitReveal = state.fileReveal?.pending == true
    LaunchedEffect(enabled, context, paths, prefix, ready, explicitReveal, memory, list, grid, tablet) {
        if (!enabled) {
            memory.clear()
            return@LaunchedEffect
        }
        if (!ready) return@LaunchedEffect
        if (context != memory.active) {
            val previous = memory.active
            // The timed Sift header can disappear while the user is scrolling.
            // Its ordinary lazy key already preserves the visible file; do not issue
            // a competing programmatic scroll for a prefix-only presentation change.
            val onlyHeaderChanged = previous != null &&
                previous.copy(hasHeader = context.hasHeader) == context
            if (previous != null && paths.isNotEmpty() && !explicitReveal && !onlyHeaderChanged) {
                val saved = memory.anchor(scope)
                val densityChanged = previous.scope == scope && previous.compactRows != context.compactRows
                val target = resolveBrowserAnchor(if (densityChanged) saved?.copy(offset = 0) else saved, paths, prefix, layout)
                when (layout) {
                    BrowserScrollLayout.LIST -> list.scrollToItem(target.index, target.offset)
                    BrowserScrollLayout.TILE_GRID -> grid.scrollToItem(target.index, target.offset)
                    BrowserScrollLayout.TABLET_LIST -> tablet.scrollToItem(target.index, target.offset)
                }
            }
            memory.active = context
        }
        if (paths.isEmpty()) return@LaunchedEffect // retain the prior anchor if a filter matches nothing
        snapshotFlow {
            when (layout) {
                BrowserScrollLayout.LIST -> VisibleBrowserRow(
                    list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }?.key,
                    list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset
                )
                BrowserScrollLayout.TILE_GRID, BrowserScrollLayout.TABLET_LIST -> {
                    val active = if (layout == BrowserScrollLayout.TILE_GRID) grid else tablet
                    VisibleBrowserRow(active.layoutInfo.visibleItemsInfo.firstOrNull { it.index == active.firstVisibleItemIndex }?.key,
                        active.firstVisibleItemIndex, active.firstVisibleItemScrollOffset)
                }
            }
        }.collect { visible ->
            if (visible.key == null) return@collect
            val index = visible.lazyIndex - prefix
            if ((visible.lazyIndex == 0 && visible.offset == 0) ||
                (index < 0 && (visible.key == "list-header" || visible.key == "parent-folder"))) {
                memory.record(scope, captureBrowserAnchor(paths, -1, 0, layout))
            } else if (paths.getOrNull(index) == visible.key) {
                // Ignore a layout frame still displaying the previous dataset.
                memory.record(scope, captureBrowserAnchor(paths, index, visible.offset, layout))
            }
        }
    }
}
