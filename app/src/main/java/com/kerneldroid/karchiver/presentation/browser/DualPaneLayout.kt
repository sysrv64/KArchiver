package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

@Composable
internal fun DualPaneLayout(
    modifier: Modifier,
    state: BrowserUiState,
    pair: DualBrowserState,
    canSwitch: Boolean,
    onActivate: (BrowserPane) -> Boolean,
    activeContent: @Composable () -> Unit,
    inactiveContent: @Composable (BrowserUiState) -> Unit
) {
    val other = pair.inactive ?: run { Box(modifier) { activeContent() }; return }
    var requested by rememberSaveable { mutableStateOf(false) }
    var ratio by rememberSaveable { mutableStateOf(0.5f) }
    var dragRatio by remember { mutableFloatStateOf(0.5f) }
    BoxWithConstraints(modifier) {
        val metrics = dualPaneMetrics(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale)
        val horizontal = metrics.horizontal
        val divider = 48.dp
        val usable = ((if (horizontal) maxWidth else maxHeight) - divider).coerceAtLeast(1.dp)
        val canExpand = metrics.canExpand
        val expanded = requested && canExpand
        val minimumRatio = metrics.minRatio
        val effectiveRatio = dualSplitRatio(ratio, minimumRatio)
        val density = LocalDensity.current
        val reverse = horizontal && LocalLayoutDirection.current == LayoutDirection.Rtl
        val maxPx = with(density) { usable.toPx() }.coerceAtLeast(1f)
        val latestActivate by rememberUpdatedState(onActivate)
        val latestActive by rememberUpdatedState(pair.active)
        val latestCanSwitch by rememberUpdatedState(canSwitch)
        val latestRatio by rememberUpdatedState(effectiveRatio)
        val activeTitle = stringResource(R.string.dual_active_pane)
        val otherTitle = stringResource(R.string.dual_inactive_pane)
        val expandTitle = stringResource(R.string.dual_expand)
        val collapseTitle = stringResource(R.string.dual_collapse)
        val resizeTitle = stringResource(R.string.dual_resize)

        fun activateAndFold(pane: BrowserPane) {
            if (pane == latestActive || latestCanSwitch && latestActivate(pane)) requested = false
        }

        val latestActiveBody by rememberUpdatedState(activeContent)
        val latestInactiveBody by rememberUpdatedState(inactiveContent)
        // Preserve the actual composed list/selection state while changing physical placement.
        val activeBody = remember { movableContentOf { latestActiveBody() } }
        val inactiveBody = remember { movableContentOf { pane: BrowserUiState -> latestInactiveBody(pane) } }
        val header: @Composable (BrowserPane, BrowserUiState, Boolean) -> Unit = { pane, snapshot, active ->
            Surface(
                color = if (active) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surfaceContainer,
                contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                    .semantics { selected = active; stateDescription = if (active) activeTitle else otherTitle }
                    .clickable(enabled = !active && canSwitch) { onActivate(pane) }
            ) {
                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(pane.name, style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                        Text(snapshot.currentDir.name.ifBlank { "/" },
                            style = MaterialTheme.typography.titleSmall, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(snapshot.query.takeIf { it.isNotBlank() } ?: snapshot.currentDir.absolutePath,
                            style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (active && expanded) IconButton(onClick = { requested = false }) {
                        Icon(AppSymbols.Close, collapseTitle)
                    }
                }
            }
        }
        val paneContent: @Composable (BrowserPane, Modifier) -> Unit = { pane, paneModifier ->
            val active = pane == pair.active
            Column(paneModifier.clip(RoundedCornerShape(16.dp))) {
                header(pane, if (active) state else other, active)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (active) activeBody() else inactiveBody(other)
                }
            }
        }
        val handle: @Composable (Modifier) -> Unit = { base ->
            val drag = rememberDraggableState { delta ->
                dragRatio = (dragRatio + delta / maxPx).coerceIn(0f, 1f)
                ratio = dualSplitRatio(dragRatio, minimumRatio)
            }
            Box(
                base.clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                    .semantics {
                        contentDescription = resizeTitle
                        progressBarRangeInfo = ProgressBarRangeInfo(effectiveRatio, minimumRatio..(1f - minimumRatio))
                        setProgress { ratio = dualSplitRatio(it, minimumRatio); true }
                        customActions = listOf(
                            CustomAccessibilityAction(collapseTitle) { requested = false; true }
                        )
                    }
                    .draggable(
                        drag, if (horizontal) Orientation.Horizontal else Orientation.Vertical,
                        reverseDirection = reverse,
                        onDragStarted = { dragRatio = latestRatio },
                        onDragStopped = { dualCollapseTarget(dragRatio)?.let(::activateAndFold) }
                    ).clickable { requested = false },
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(if (horizontal) 4.dp else 30.dp, if (horizontal) 30.dp else 4.dp)
                    .clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.onSurfaceVariant))
            }
        }
        if (expanded) {
            if (horizontal) Row(Modifier.fillMaxSize()) {
                paneContent(BrowserPane.A, Modifier.weight(effectiveRatio).fillMaxHeight())
                handle(Modifier.width(divider).fillMaxHeight())
                paneContent(BrowserPane.B, Modifier.weight(1f - effectiveRatio).fillMaxHeight())
            } else Column(Modifier.fillMaxSize()) {
                paneContent(BrowserPane.A, Modifier.weight(effectiveRatio).fillMaxWidth())
                handle(Modifier.height(divider).fillMaxWidth())
                paneContent(BrowserPane.B, Modifier.weight(1f - effectiveRatio).fillMaxWidth())
            }
        } else Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) { activeBody() }
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable(enabled = canSwitch) { onActivate(pair.active.other()) }
                        .semantics { stateDescription = otherTitle }
                        .padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(pair.active.other().name, style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(other.currentDir.name.ifBlank { "/" },
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(other.currentDir.absolutePath,
                                style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (canExpand) {
                        var travel by remember { mutableFloatStateOf(0f) }
                        val drag = rememberDraggableState { travel += it }
                        IconButton(onClick = { requested = true },
                            modifier = Modifier.draggable(drag, Orientation.Vertical,
                                onDragStarted = { travel = 0f },
                                onDragStopped = { if (travel < -16f) requested = true })) {
                            Icon(AppSymbols.KeyboardArrowUp, expandTitle)
                        }
                    }
                }
            }
        }
    }
}
