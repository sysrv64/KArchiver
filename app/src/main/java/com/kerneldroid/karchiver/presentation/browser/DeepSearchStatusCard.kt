@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.kerneldroid.karchiver.presentation.browser

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.search.DeepSearchPhase
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.SymbolIcon

/** Managed outside the lazy item so an off-screen success can expire and finish its motion. */
internal class SiftHeaderPresentation(
    val composed: Boolean,
    val visible: Boolean,
    val fraction: State<Float>
)

@Composable
internal fun rememberSiftHeaderPresentation(state: BrowserUiState): SiftHeaderPresentation =
    key(state.currentDir, state.query) {
        val completedAt = state.searchCompletedAtMillis
        var successPending by remember(completedAt) {
            mutableStateOf(siftCompletionRemainingMillis(completedAt, SystemClock.elapsedRealtime()) > 0L)
        }
        LaunchedEffect(completedAt) {
            val remaining = siftCompletionRemainingMillis(completedAt, SystemClock.elapsedRealtime())
            if (remaining > 0) delay(remaining)
            successPending = false
        }
        val visible = state.searchDeep && state.query.isNotBlank() &&
            (state.searchPhase != null || state.searchStopped || state.searchFailed || successPending)
        val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
        val transition = updateTransition(visible, label = "siftHeaderVisibility")
        val fraction = transition.animateFloat(
            transitionSpec = { if (motion) tween(durationMillis = 200) else snap() },
            label = "siftHeaderSize"
        ) { if (it) 1f else 0f }
        SiftHeaderPresentation(transition.currentState || transition.targetState, visible, fraction)
    }

/** Shrink toward the top, never overlay the results. Capturing the state in layout avoids
 * rebuilding all search rows on every animation frame. */
private fun Modifier.siftHeaderMotion(fraction: State<Float>): Modifier = clipToBounds().layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0))
    val height = (placeable.height * fraction.value.coerceIn(0f, 1f)).roundToInt()
    layout(placeable.width, constraints.constrainHeight(height)) { placeable.placeRelative(0, 0) }
}

/** A normal lazy header, not a sticky toolbar. Counts are measured, never fake percentages. */
@Composable
internal fun DeepSearchStatusCard(
    state: BrowserUiState,
    onPause: () -> Unit,
    onContinue: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
    connectedToNextRow: Boolean = false,
    visibilityFraction: State<Float>? = null,
) {
    val phase = state.searchPhase
    val scanned = pluralStringResource(
        if (state.searchCapped) R.plurals.browser_scanned_files_limit else R.plurals.browser_scanned_files,
        state.searchScanned, state.searchScanned
    )
    val counts = if (state.searchSkippedEncrypted == 0 && state.searchSkippedLimited == 0) scanned
    else stringResource(R.string.browser_sift_progress_skipped, scanned, state.searchSkippedEncrypted, state.searchSkippedLimited)
    // Bounds and corners move together. The two top corners never change.
    val fraction = visibilityFraction?.value?.coerceIn(0f, 1f) ?: 1f
    val bottom = if (connectedToNextRow) (20f - 16f * fraction).dp else 20.dp
    val animatedModifier = if (visibilityFraction != null) {
        modifier.siftHeaderMotion(visibilityFraction).alpha(fraction)
    } else modifier
    val contentMotion = if (LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled) {
        Modifier.animateContentSize(animationSpec = KArchiverMotion.snappySize)
    } else Modifier
    Surface(
        animatedModifier.then(contentMotion).fillMaxWidth().testTag(BrowserSiftHeaderTag),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = bottom, bottomEnd = bottom),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        BoxWithConstraints(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)) {
            val hasActions = phase != null || state.searchStopped || state.searchFailed
            val stacked = hasActions && (maxWidth < 260.dp || LocalDensity.current.fontScale >= 1.3f)
            val verticallyStackedActions = maxWidth < 96.dp && phase != null
            val status: @Composable (Modifier) -> Unit = { textModifier ->
                Column(textModifier) {
                    val title = stringResource(when {
                        phase == DeepSearchPhase.PAUSED -> R.string.browser_deep_search_paused
                        phase != null -> R.string.browser_deep_search_running
                        state.searchFailed -> R.string.browser_deep_search_failed
                        state.searchStopped -> R.string.browser_deep_search_stopped
                        else -> R.string.browser_deep_search_complete
                    })
                    Box {
                        if (phase != null) {
                            // The invisible alternative only reserves its measured height.
                            // This avoids a wrapped title shifting the rows on pause/resume,
                            // especially in a narrow dual pane or with large system text.
                            Text(
                                stringResource(if (phase == DeepSearchPhase.PAUSED)
                                    R.string.browser_deep_search_running else R.string.browser_deep_search_paused),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.alpha(0f).clearAndSetSemantics { }
                            )
                        }
                        Text(title, style = MaterialTheme.typography.titleSmall)
                    }
                    Text(counts, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        minLines = if (phase != null) 2 else 1)
                }
            }
            val actions: @Composable () -> Unit = {
                if (phase != null) {
                    val paused = phase == DeepSearchPhase.PAUSED
                    SearchIconAction(
                        label = stringResource(if (paused) R.string.browser_deep_search_continue else R.string.browser_deep_search_pause),
                        onClick = if (paused) onContinue else onPause
                    ) { SearchTransportIcon(if (paused) TransportIcon.PLAY else TransportIcon.PAUSE) }
                    SearchIconAction(stringResource(R.string.browser_deep_search_stop), onStop) {
                        SearchTransportIcon(TransportIcon.STOP)
                    }
                } else if (state.searchStopped || state.searchFailed) {
                    SearchIconAction(stringResource(R.string.browser_deep_search_restart), onRestart) {
                        SymbolIcon(AppSymbols.Refresh, null, Modifier.size(24.dp))
                    }
                }
            }
            Column(Modifier.fillMaxWidth()) {
                if (stacked) {
                    // Keep both 48dp controls intact without crushing text to a
                    // few characters per line on small panes or larger fonts.
                    status(Modifier.fillMaxWidth().padding(end = 8.dp))
                    if (verticallyStackedActions) {
                        Column(Modifier.align(Alignment.End)) { actions() }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        status(Modifier.weight(1f).padding(end = 4.dp))
                        actions()
                    }
                }
                if (phase != null) {
                    // Material3 1.5's indeterminate wavy indicator measures 10dp.
                    // Reserve the same slot while paused so the first result never shifts.
                    Box(Modifier.fillMaxWidth().padding(end = 8.dp).height(10.dp), contentAlignment = Alignment.Center) {
                        if (phase == DeepSearchPhase.RUNNING) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchIconAction(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label }
    ) { icon() }
}

private enum class TransportIcon { PAUSE, PLAY, STOP }

/** The bundled symbol font doesn't include transport glyphs. Draw these three
 * standard geometric symbols instead of silently rendering missing ligatures. */
@Composable
private fun SearchTransportIcon(icon: TransportIcon) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val u = size.minDimension / 24f
        fun rect(x: Float, y: Float, w: Float, h: Float, radius: Float) = drawRoundRect(
            tint, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(radius * u)
        )
        when (icon) {
            TransportIcon.PAUSE -> {
                rect(6f, 5f, 4f, 14f, 1f)
                rect(14f, 5f, 4f, 14f, 1f)
            }
            TransportIcon.STOP -> rect(6f, 6f, 12f, 12f, 2f)
            TransportIcon.PLAY -> {
                val triangle = Path().apply {
                    moveTo(8f * u, 5.5f * u)
                    lineTo(19f * u, 12f * u)
                    lineTo(8f * u, 18.5f * u)
                    close()
                }
                drawPath(triangle, tint)
                drawPath(triangle, tint, style = Stroke(width = 1.3f * u, join = StrokeJoin.Round))
            }
        }
    }
}
