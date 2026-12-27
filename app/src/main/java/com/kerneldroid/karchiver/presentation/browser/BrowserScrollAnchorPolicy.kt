package com.kerneldroid.karchiver.presentation.browser

internal enum class BrowserScrollLayout { LIST, TILE_GRID, TABLET_LIST }

/** Bounded neighborhood retains meaningful nearby items even when a filter hides the anchor. */
internal data class BrowserScrollAnchor(
    val path: String?,
    val index: Int,
    val offset: Int,
    val nearby: List<String>,
    val layout: BrowserScrollLayout,
)

internal data class BrowserScrollTarget(val index: Int, val offset: Int)

internal fun captureBrowserAnchor(
    paths: List<String>, index: Int, offset: Int, layout: BrowserScrollLayout
): BrowserScrollAnchor {
    if (index !in paths.indices) return BrowserScrollAnchor(null, 0, 0, emptyList(), layout)
    val nearby = (1..16).flatMap { distance ->
        listOfNotNull(paths.getOrNull(index + distance), paths.getOrNull(index - distance))
    }
    return BrowserScrollAnchor(paths[index], index, offset.coerceAtLeast(0), nearby, layout)
}

internal fun resolveBrowserAnchor(
    anchor: BrowserScrollAnchor?, paths: List<String>, prefix: Int, layout: BrowserScrollLayout
): BrowserScrollTarget {
    if (anchor?.path == null || paths.isEmpty()) return BrowserScrollTarget(0, 0)
    val wanted = (listOf(anchor.path) + anchor.nearby).withIndex().associate { it.value to it.index }
    val match = paths.indices.asSequence().filter { paths[it] in wanted }.minByOrNull { wanted.getValue(paths[it]) }
    val index = match ?: anchor.index.coerceIn(paths.indices)
    return BrowserScrollTarget(index + prefix,
        if (match != null && paths[match] == anchor.path && anchor.layout == layout) anchor.offset else 0)
}
