package com.kerneldroid.karchiver.presentation.browser

import kotlin.math.roundToInt

/** A single geometry model for collapsed, expanding, resized and folded panes.
 * Every pixel belongs to one slot; the divider never overlays a scrolling file list. */
internal data class PaneRect(val x: Int, val y: Int, val width: Int, val height: Int)
internal data class DualPaneFrame(val a: PaneRect, val b: PaneRect, val seam: PaneRect, val dock: PaneRect)

internal fun dualPaneFrame(
    width: Int, height: Int, horizontal: Boolean, expansion: Float,
    active: BrowserPane, split: Float, controlExtent: Int,
): DualPaneFrame {
    val w = width.coerceAtLeast(0)
    val h = height.coerceAtLeast(0)
    val t = expansion.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
    val ratio = split.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0.5f
    val aFraction = if (active == BrowserPane.A) 1f - t * (1f - ratio) else t * ratio
    val dockMax = controlExtent.coerceIn(0, h)
    if (horizontal) {
        val dock = (dockMax * (1f - t)).roundToInt().coerceIn(0, dockMax)
        val paneHeight = h - dock
        val seamMax = controlExtent.coerceIn(0, w)
        val seam = (seamMax * t).roundToInt().coerceIn(0, seamMax)
        val usable = w - seam
        val a = (usable * aFraction).roundToInt().coerceIn(0, usable)
        return DualPaneFrame(
            PaneRect(0, 0, a, paneHeight), PaneRect(a + seam, 0, usable - a, paneHeight),
            PaneRect(a, 0, seam, paneHeight), PaneRect(0, paneHeight, w, dock)
        )
    }
    val seam = (dockMax * t).roundToInt().coerceIn(0, dockMax)
    val dock = dockMax - seam
    val usable = h - dockMax
    val a = (usable * aFraction).roundToInt().coerceIn(0, usable)
    return DualPaneFrame(
        PaneRect(0, 0, w, a), PaneRect(0, a + seam, w, usable - a),
        PaneRect(0, a, w, seam), PaneRect(0, h - dock, w, dock)
    )
}

/** Keep the unclamped gesture ratio for either edge-fold, and clamp only the visible divider.
 * The caller supplies logical deltas (reversed by Compose in horizontal RTL). */
internal data class DualDragPosition(val raw: Float, val visible: Float)
internal fun dualDragPosition(raw: Float, deltaPx: Float, usablePx: Float, minimum: Float): DualDragPosition {
    val base = raw.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0.5f
    val delta = if (deltaPx.isFinite() && usablePx.isFinite() && usablePx > 0f) deltaPx / usablePx else 0f
    val next = (base + delta).coerceIn(0f, 1f)
    return DualDragPosition(next, dualSplitRatio(next, minimum))
}
