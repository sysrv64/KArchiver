@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.kerneldroid.karchiver.presentation.browser

import android.os.Environment
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled

private val DualControlExtent = 48.dp
internal const val DualGripTag = "dual-grip"
internal const val DualDockTag = "dual-dock"
internal const val DualGlobalChipsTag = "dual-global-chips"
internal const val DualUpperChipsTag = "dual-upper-chips"
internal const val DualUpperBreadcrumbsTag = "dual-upper-breadcrumbs"
internal const val DualLowerBreadcrumbsTag = "dual-lower-breadcrumbs"
internal const val DualPaneATag = "dual-pane-a"
internal const val DualPaneBTag = "dual-pane-b"

@Composable
internal fun DualPaneLayout(
    modifier: Modifier,
    state: BrowserUiState,
    pair: DualBrowserState,
    volumes: List<AppVolume> = emptyList(),
    canSwitch: Boolean,
    hideDock: Boolean = false,
    onActivate: (BrowserPane) -> Boolean,
    onInactiveHidden: (BrowserPane) -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    lowerHeader: @Composable (BrowserUiState, () -> Boolean) -> Unit,
    activeContent: @Composable () -> Unit,
    inactiveContent: @Composable (BrowserUiState, () -> Boolean) -> Unit
) {
    val other = pair.inactive ?: run { Box(modifier) { activeContent() }; return }
    var requested by rememberSaveable { mutableStateOf(false) }
    var constrainedFold by remember { mutableStateOf(false) }
    var ratio by rememberSaveable { mutableStateOf(0.5f) }
    var dragRatio by remember { mutableFloatStateOf(0.5f) }
    var dragStartRatio by remember { mutableFloatStateOf(0.5f) }
    var reopenRatio by rememberSaveable { mutableStateOf(0.5f) }
    var resizing by remember { mutableStateOf(false) }
    val motion = LocalMicroAnimationsEnabled.current
    val haptics = LocalHapticFeedback.current
    BoxWithConstraints(modifier) {
        val rootMaxWidth = maxWidth
        val fontScale = LocalDensity.current.fontScale
        val metrics = dualPaneMetrics(rootMaxWidth.value, maxHeight.value, fontScale)
        val horizontal = metrics.horizontal
        val usable = ((if (horizontal) maxWidth else maxHeight) - DualControlExtent).coerceAtLeast(1.dp)
        val expanded = requested && dualCanAutoExpand(
            rootMaxWidth.value, maxHeight.value, fontScale, constrainedFold
        )
        SideEffect {
            // Losing the breadcrumb row in a constrained fold can enlarge the
            // content just enough to expand again; require extra room first.
            if (requested && !metrics.canExpand) constrainedFold = true
            else if (!requested || expanded) constrainedFold = false
            onExpandedChange(expanded)
        }
        val minimumRatio = metrics.minRatio
        val effectiveRatio = dualSplitRatio(ratio, minimumRatio)
        val density = LocalDensity.current
        val reverse = horizontal && LocalLayoutDirection.current == LayoutDirection.Rtl
        val maxPx = with(density) { usable.toPx() }.coerceAtLeast(1f)
        val latestActivate by rememberUpdatedState(onActivate)
        val latestActive by rememberUpdatedState(pair.active)
        val latestCanSwitch by rememberUpdatedState(canSwitch)
        val latestInactiveHidden by rememberUpdatedState(onInactiveHidden)
        val activeTitle = stringResource(R.string.dual_active_pane)
        val expandTitle = stringResource(R.string.dual_expand)
        val collapseTitle = stringResource(R.string.dual_collapse)
        val resizeTitle = stringResource(R.string.dual_resize)
        val switchTitle = stringResource(R.string.dual_switch_folder, other.currentDir.absolutePath)
        val internalRoot = Environment.getExternalStorageDirectory()
        val internalLabel = stringResource(R.string.browser_internal_storage)
        val folderName = browserFolderTitle(other.currentDir, volumes, internalRoot, internalLabel)
        val activeLocation = browserFolderTitle(state.currentDir, volumes, internalRoot, internalLabel)
        val activeDescription = stringResource(R.string.dual_pane_title, activeTitle, activeLocation)

        // Geometry is intentionally calm/non-overshooting; the smaller color and
        // grip effects use the same expressive motion tokens as the rest of the app.
        val rawExpansion by animateFloatAsState(
            targetValue = if (expanded) 1f else 0f,
            animationSpec = if (motion) spring(dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 520f, visibilityThreshold = 0.001f) else snap(), label = "dualExpansion"
        )
        val expansion = rawExpansion.coerceIn(0f, 1f)
        val animatedRatio by animateFloatAsState(
            targetValue = effectiveRatio,
            animationSpec = if (motion && !resizing) KArchiverMotion.snappyFloat else snap(),
            label = "dualRatio"
        )
        val latestRatio by rememberUpdatedState(dualSplitRatio(animatedRatio, minimumRatio))
        val seamReady = expanded && expansion >= 0.999f
        val dockVisibility by animateFloatAsState(
            targetValue = if (hideDock) 0f else (1f - expansion),
            animationSpec = if (motion) KArchiverMotion.snappyFloat else snap(),
            label = "dualDockVisibility"
        )
        val dockReady = !expanded && !hideDock && expansion <= 0.001f && dockVisibility >= 0.999f
        val latestDockReady by rememberUpdatedState(dockReady)
        val dockSlidePx = with(density) { (48.dp + WindowInsets.navigationBars.getBottom(this).toDp()).toPx() }
        val latestSeamReady by rememberUpdatedState(seamReady)
        LaunchedEffect(seamReady) { if (!seamReady) resizing = false }
        LaunchedEffect(expanded) {
            // A constrained viewport can fold without a user drag.
            if (!expanded) latestInactiveHidden(latestActive.other())
        }
        val gripLength by animateDpAsState(
            if (resizing) 52.dp else 40.dp,
            if (motion) KArchiverMotion.liquidCorner else snap(), label = "dualGripLength"
        )
        val gripTint by animateColorAsState(
            if (resizing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            if (motion) KArchiverMotion.liquidColor else snap(), label = "dualGripTint"
        )

        fun switchPane(pane: BrowserPane): Boolean {
            if (pane == latestActive) return true
            if (!latestCanSwitch || !latestActivate(pane)) return false
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            return true
        }
        fun fold(restoreRatio: Float = latestRatio, keep: BrowserPane = latestActive) {
            latestInactiveHidden(keep.other())
            reopenRatio = dualSplitRatio(restoreRatio, minimumRatio)
            requested = false
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        }
        fun expand() {
            if (metrics.canExpand && latestDockReady) {
                ratio = dualSplitRatio(reopenRatio, minimumRatio)
                constrainedFold = false
                requested = true
                haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            }
        }

        // A collapsed switch has a restrained enter effect; never duplicate an
        // active list or its VM callbacks in an AnimatedContent outgoing subtree.
        val swap = remember { Animatable(1f) }
        var previousActive by remember { mutableStateOf(pair.active) }
        LaunchedEffect(pair.active, motion) {
            val changed = previousActive != pair.active
            previousActive = pair.active
            if (changed && motion && !expanded && expansion < 0.05f) {
                swap.snapTo(0f)
                swap.animateTo(1f, KArchiverMotion.snappyFloat)
            } else swap.snapTo(1f)
        }
        val swapDirection = (if (pair.active == BrowserPane.A) -1f else 1f) *
            (if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f)
        val swapDistance = with(density) { 12.dp.toPx() }
        // Compose content inside its physical slot. Movable role-based content could
        // carry remembered gesture/animation state into the other pane during handoff.
        val paneContent: @Composable (BrowserPane) -> Unit = { pane ->
            val active = pane == pair.active
            val lower = pane == BrowserPane.B
            val paneCorner = ((if (lower) 10f else 14f) * expansion).dp
            Box(Modifier.fillMaxSize()
                .then(if (expansion > 0.001f) {
                    Modifier.clip(RoundedCornerShape(paneCorner)).then(
                        if (lower) Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow) else Modifier
                    )
                } else Modifier.clipToBounds())
                .testTag(if (pane == BrowserPane.A) DualPaneATag else DualPaneBTag)
                .then(if (active) Modifier.graphicsLayer {
                    val v = swap.value.coerceIn(0f, 1f)
                    alpha = 0.78f + 0.22f * v
                    translationX = swapDistance * swapDirection * (1f - v)
                } else if (!seamReady) Modifier.clearAndSetSemantics { }
                    .graphicsLayer { alpha = expansion } else Modifier)) {
                Column(Modifier.fillMaxSize()) {
                    if (lower && expanded) {
                        lowerHeader(if (active) state else other) { latestSeamReady }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        if (active) activeContent()
                        else if (expansion > 0.001f) inactiveContent(other) { latestSeamReady }
                    }
                }
            }
        }
        val otherArrow = when {
            horizontal && pair.active == BrowserPane.A -> AppSymbols.ChevronRight
            horizontal -> AppSymbols.ArrowBack
            pair.active == BrowserPane.A -> AppSymbols.ArrowDownward
            else -> AppSymbols.ArrowUpward
        }
        val navBottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
        val seamSwitch: @Composable (Modifier) -> Unit = { base ->
            if (horizontal) DualIconAction(otherArrow, switchTitle, seamReady && canSwitch, base) {
                if (latestSeamReady) switchPane(pair.active.other())
            } else FolderSwitch(
                name = folderName,
                label = switchTitle,
                symbol = null,
                enabled = seamReady && canSwitch,
                modifier = base,
                compact = true,
                alignStart = true
            ) {
                if (latestSeamReady) switchPane(pair.active.other())
            }
        }
        val handle: @Composable () -> Unit = {
            val drag = rememberDraggableState { delta ->
                val next = dualDragPosition(dragRatio, delta, maxPx, minimumRatio)
                dragRatio = next.raw
                ratio = next.visible
            }
            Box(
                Modifier.size(DualControlExtent).testTag(DualGripTag)
                    .clip(CircleShape)
                    .then(if (resizing) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh) else Modifier)
                    .semantics {
                        contentDescription = resizeTitle
                        stateDescription = activeDescription
                        progressBarRangeInfo = ProgressBarRangeInfo(effectiveRatio, minimumRatio..(1f - minimumRatio))
                        if (seamReady) {
                            setProgress {
                                if (!latestSeamReady) false else {
                                    ratio = dualSplitRatio(it, minimumRatio)
                                    true
                                }
                            }
                            customActions = listOf(CustomAccessibilityAction(collapseTitle) {
                                if (!latestSeamReady) false else { fold(); true }
                            }) + if (canSwitch) listOf(CustomAccessibilityAction(switchTitle) {
                                latestSeamReady && switchPane(pair.active.other())
                            }) else emptyList()
                        } else disabled()
                    }
                    .draggable(
                        drag, if (horizontal) Orientation.Horizontal else Orientation.Vertical,
                        enabled = seamReady, reverseDirection = reverse,
                        onDragStarted = {
                            dragRatio = latestRatio
                            dragStartRatio = dragRatio
                            ratio = dragRatio
                            resizing = true
                        },
                        onDragStopped = {
                            resizing = false
                            if (latestSeamReady) dualCollapseTarget(dragRatio)?.let { target ->
                                if (switchPane(target)) fold(dragStartRatio, keep = target)
                            }
                        }
                    ).clickable(enabled = seamReady, onClickLabel = collapseTitle) {
                        if (latestSeamReady) fold()
                    },
                contentAlignment = Alignment.Center
            ) {
                // A clean rounded grabber bar without decorative dots or fold arrow buttons.
                Box(
                    Modifier.size(
                        if (horizontal) 4.dp else gripLength,
                        if (horizontal) gripLength else 4.dp
                    )
                        .clip(RoundedCornerShape(2.dp))
                        .background(gripTint)
                )
            }
        }
        val seamBody: @Composable () -> Unit = {
            if (horizontal) Box(Modifier.requiredWidth(DualControlExtent).fillMaxHeight()) {
                Box(Modifier.align(Alignment.TopCenter)) { seamSwitch(Modifier.size(DualControlExtent)) }
                Box(Modifier.align(Alignment.Center)) { handle() }
            } else Box(Modifier.fillMaxWidth().requiredHeight(DualControlExtent)) {
                val maxLabelWidth = ((rootMaxWidth - DualControlExtent) / 2f - 16.dp).coerceAtLeast(64.dp)
                Box(Modifier.align(Alignment.CenterStart).padding(start = 12.dp).widthIn(max = maxLabelWidth)) {
                    seamSwitch(Modifier)
                }
                Box(Modifier.align(Alignment.Center)) { handle() }
            }
        }
        val tabShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 0.dp, bottomEnd = 0.dp)
        val surfaceColor = MaterialTheme.colorScheme.surface
        val scrimColor = MaterialTheme.colorScheme.scrim
        val tabBottomPadding = navBottom.coerceAtLeast(2.dp)
        val dockBody: @Composable () -> Unit = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.45f to surfaceColor.copy(alpha = 0.55f),
                            1f to surfaceColor
                        )
                    )
                    .padding(top = 20.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                // Bottom-anchored drawer tab with rounded top corners only and a theme shadow.
                Surface(
                    shape = tabShape,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .widthIn(min = 212.dp, max = 296.dp)
                        .shadow(
                            elevation = 10.dp,
                            shape = tabShape,
                            clip = false,
                            ambientColor = scrimColor.copy(alpha = 0.4f),
                            spotColor = scrimColor.copy(alpha = 0.4f)
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .padding(start = 12.dp, end = 6.dp, top = 2.dp, bottom = tabBottomPadding)
                            .height(36.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        FolderSwitch(
                            name = folderName,
                            label = switchTitle,
                            symbol = AppSymbols.FolderOpen,
                            enabled = dockReady && canSwitch,
                            modifier = Modifier.weight(1f, fill = false),
                            compact = true
                        ) {
                            if (latestDockReady) switchPane(pair.active.other())
                        }
                        if (metrics.canExpand) {
                            var travel by remember { mutableFloatStateOf(0f) }
                            val threshold = with(density) { 24.dp.toPx() }
                            val drag = rememberDraggableState { travel += it }
                            DualIconAction(
                                AppSymbols.KeyboardArrowUp,
                                expandTitle,
                                dockReady,
                                Modifier.draggable(
                                    drag,
                                    Orientation.Vertical,
                                    enabled = dockReady,
                                    onDragStarted = { travel = 0f },
                                    onDragStopped = { if (travel < -threshold) expand() }
                                ),
                                compact = true
                            ) { expand() }
                        }
                    }
                }
            }
        }

        // A/B, seam and bottom dock stay in one layout. Taking space from the
        // dock while revealing the seam lets both physical active panes expand
        // from the same full viewport, including B in a vertical split.
        Layout(
            content = {
                paneContent(BrowserPane.A)
                paneContent(BrowserPane.B)
                Box(Modifier.fillMaxSize().clipToBounds().graphicsLayer { alpha = expansion }
                    .then(if (!seamReady) Modifier.clearAndSetSemantics { } else Modifier),
                    contentAlignment = Alignment.Center) {
                    if (expansion > 0.001f) seamBody()
                }
                Box(Modifier.testTag(DualDockTag)
                    .graphicsLayer {
                        alpha = dockVisibility.coerceIn(0f, 1f)
                        translationY = (1f - dockVisibility.coerceIn(0f, 1f)) * dockSlidePx
                    }
                    .then(if (!dockReady) Modifier.clearAndSetSemantics { } else Modifier),
                    contentAlignment = Alignment.BottomCenter) {
                    if (dockVisibility > 0.001f) dockBody()
                }
            }, modifier = Modifier.fillMaxSize()
        ) { measurables, constraints ->
            val frame = dualPaneFrame(constraints.maxWidth, constraints.maxHeight, horizontal,
                expansion, pair.active, dualSplitRatio(animatedRatio, minimumRatio), DualControlExtent.roundToPx())
            val aPlaceable = measurables[0].measure(Constraints.fixed(frame.a.width, frame.a.height))
            val bPlaceable = measurables[1].measure(Constraints.fixed(frame.b.width, frame.b.height))
            val seamPlaceable = measurables[2].measure(Constraints.fixed(frame.seam.width, frame.seam.height))
            val dockPlaceable = measurables[3].measure(
                Constraints(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            layout(constraints.maxWidth, constraints.maxHeight) {
                if (hideDock) {
                    dockPlaceable.placeRelative(0, constraints.maxHeight - dockPlaceable.height, zIndex = -1f)
                    aPlaceable.placeRelative(frame.a.x, frame.a.y)
                    bPlaceable.placeRelative(frame.b.x, frame.b.y)
                    seamPlaceable.placeRelative(frame.seam.x, frame.seam.y)
                } else {
                    aPlaceable.placeRelative(frame.a.x, frame.a.y)
                    bPlaceable.placeRelative(frame.b.x, frame.b.y)
                    seamPlaceable.placeRelative(frame.seam.x, frame.seam.y)
                    dockPlaceable.placeRelative(0, constraints.maxHeight - dockPlaceable.height, zIndex = 1f)
                }
            }
        }
    }
}

@Composable
private fun DualIconAction(symbol: AppSymbol, label: String, enabled: Boolean,
    modifier: Modifier = Modifier, compact: Boolean = false, onClick: () -> Unit) {
    val size = if (compact) 34.dp else DualControlExtent
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()
    ) {
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(size)) {
            Icon(symbol, label, Modifier.size(if (compact) 18.dp else 20.dp))
        }
    }
}

@Composable
private fun FolderSwitch(name: String, label: String, symbol: AppSymbol?, enabled: Boolean,
    modifier: Modifier = Modifier, compact: Boolean = false, alignStart: Boolean = false, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), modifier = modifier
    ) {
        TextButton(
            onClick = onClick, enabled = enabled,
            modifier = Modifier
                .defaultMinSize(minWidth = 1.dp, minHeight = if (compact) 34.dp else DualControlExtent)
                .heightIn(min = if (compact) 34.dp else DualControlExtent)
                .semantics { contentDescription = label },
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        ) {
            if (symbol != null) {
                Icon(symbol, null, Modifier.size(if (compact) 16.dp else 18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(
                name,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (alignStart) androidx.compose.ui.text.style.TextAlign.Start
                else androidx.compose.ui.text.style.TextAlign.Unspecified
            )
        }
    }
}
