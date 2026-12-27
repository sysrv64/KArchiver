package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.data.space.inspectLocalArchive
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

private val DialogEmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

private val units = intArrayOf(R.string.bridge_bytes, R.string.bridge_kib, R.string.bridge_mib,
    R.string.bridge_gib, R.string.bridge_tib)

private fun spaceUnit(bytes: Long): Int {
    var unit = 0
    while (unit < units.lastIndex && bytes >= (1L shl ((unit + 1) * 10))) unit++
    return unit
}

/** Do not show "need 65.04, available 65.03" for an exact fit of 65.0390625 MiB. */
internal fun needsExactSpaceAmounts(required: Long, available: Long): Boolean {
    if (required > available) return false
    val scale = BigDecimal.valueOf(1L shl (10 * spaceUnit(required)))
    val rounded = BigDecimal.valueOf(required).divide(scale, 2, RoundingMode.CEILING)
    return rounded.multiply(scale) > BigDecimal.valueOf(available)
}

/** Round demand up and available capacity down, without floating-point precision loss. */
internal fun displaySpaceAmount(
    bytes: Long, up: Boolean, locale: Locale, exact: Boolean = false
): Pair<String, Int> {
    require(bytes >= 0L)
    val unit = if (exact) 0 else spaceUnit(bytes)
    val quantum = 1L shl (10 * unit)
    val value = BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(quantum), 2,
        if (up) RoundingMode.CEILING else RoundingMode.FLOOR)
    val formatter = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
    return formatter.format(value) to units[unit]
}

@Composable
private fun spaceAmount(bytes: Long, up: Boolean, exact: Boolean = false): String {
    val (number, unit) = displaySpaceAmount(bytes, up, LocalConfiguration.current.locales[0], exact)
    return number + "\u00a0" + stringResource(unit)
}

@Composable
internal fun SpaceCheckContent(
    request: SpaceCheckRequest,
    onPauseDismiss: () -> Unit,
    inspect: suspend (SpaceCheckRequest) -> SpaceCheckResult = ::inspectLocalArchive
) {
    var attempt by remember(request) { mutableIntStateOf(0) }
    // Synchronous key reset: never render the previous destination during recomposition.
    var result by remember(request, attempt) { mutableStateOf<SpaceCheckResult?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { onPauseDismiss() }
    LaunchedEffect(request, attempt) {
        observeSpaceCheck(
            inspect = { if (request.eligible()) inspect(request) else SpaceCheckResult.Unavailable() },
            publish = { result = it }
        )
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    AppSymbols.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    request.destination.absolutePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        val current = result
        when (current) {
            null -> {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            stringResource(R.string.bridge_required, "—"),
                            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            stringResource(R.string.bridge_reserve, "—"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text(
                            stringResource(R.string.bridge_available, "—"),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium
                        )
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                Text(
                    stringResource(R.string.bridge_advisory),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is SpaceCheckResult.Unavailable -> {
                val reason = when (current.reason) {
                    SpaceCheckResult.Reason.TARGET -> R.string.bridge_empty_folder
                    SpaceCheckResult.Reason.STALE -> R.string.bridge_stale
                    SpaceCheckResult.Reason.UNSUPPORTED -> R.string.bridge_unsupported
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        stringResource(reason),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
                Text(
                    stringResource(R.string.bridge_advisory),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is SpaceCheckResult.Estimate -> {
                val free = current.available
                val exact = needsExactSpaceAmounts(current.required, free)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            stringResource(R.string.bridge_required, spaceAmount(current.required, true, exact)),
                            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            stringResource(R.string.bridge_reserve, spaceAmount(current.reserve, true)),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text(
                            stringResource(R.string.bridge_available, spaceAmount(free, false, exact)),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                if (current.required > free) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(AppSymbols.Warning, null, modifier = Modifier.size(18.dp))
                            Text(
                                stringResource(R.string.bridge_shortfall, spaceAmount(current.required - free, true)),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.bridge_advisory),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = { attempt++ }, enabled = current != null) {
                Icon(AppSymbols.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.bridge_refresh))
            }
        }
    }
}

@Composable
internal fun SpaceCheckDialog(
    request: SpaceCheckRequest,
    onDismiss: () -> Unit,
    onChooseFolder: () -> Unit,
    inspect: suspend (SpaceCheckRequest) -> SpaceCheckResult = ::inspectLocalArchive
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bridge_check_space)) },
        text = {
            SpaceCheckContent(
                request = request,
                onPauseDismiss = onDismiss,
                inspect = inspect
            )
        },
        confirmButton = {
            TextButton(onClick = onChooseFolder) { Text(stringResource(R.string.bridge_choose_folder)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.bridge_back)) }
        }
    )
}
