package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceRow
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import java.io.File

private const val PLACEHOLDER_METRIC = "—"

@Composable
internal fun SpaceMetricRow(
    label: String,
    value: String,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    emphasize: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = labelColor,
            fontWeight = if (emphasize) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = valueColor,
            fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
internal fun EngineSpaceCheckContent(
    destination: File,
    ordinary: BrowserOrdinarySpaceResult?,
    plan: LowSpacePlan?,
    moltSupported: Boolean,
    moltExpired: Boolean,
    moltBudgetUnavailable: Boolean,
    activeWork: Boolean,
    onRefresh: () -> Unit
) {
    val isScanning = !activeWork && (ordinary == null || (moltSupported && !moltExpired && !moltBudgetUnavailable && plan == null))
    SpaceCheckViewport {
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
                    text = destination.absolutePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (activeWork) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp)) {
                    SpaceCheckDetail(stringResource(R.string.browser_another_operation))
                }
            }
        } else {
            // Keep the header independent of the measured results. Missing
            // source metadata is a limitation, not a zero-byte archive.
            Text(stringResource(R.string.low_space_check_label_normal), style = MaterialTheme.typography.titleSmall)
            // Placeholder and result occupy the same metrics. Unknown is distinct
            // from zero and from the independently known free-space capacity.
            val unknown = stringResource(R.string.browser_unknown)
            val estimate = ordinary as? BrowserOrdinarySpaceResult.Estimate
            if (estimate?.packedSourceBytes != null || estimate?.declaredBytes != null) {
                SpaceMetricRow(stringResource(R.string.space_check_input_size),
                    estimate.packedSourceBytes?.let { formatBytes(it) } ?: unknown)
                SpaceMetricRow(stringResource(R.string.space_check_declared),
                    estimate.declaredBytes?.let { formatBytes(it) } ?: unknown)
            }
            SpaceCheckLoadingIndicator(isScanning)
            when (ordinary) {
                null -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.space_check_destination_volume), style = MaterialTheme.typography.labelLarge)
                            SpaceMetricRow(stringResource(R.string.space_check_need), PLACEHOLDER_METRIC)
                            SpaceMetricRow(stringResource(R.string.space_check_free), PLACEHOLDER_METRIC, emphasize = true)
                        }
                    }
                }
                BrowserOrdinarySpaceResult.Stale -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            SpaceCheckDetail(stringResource(R.string.bridge_stale))
                        }
                    }
                }
                BrowserOrdinarySpaceResult.Unavailable -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            SpaceCheckDetail(stringResource(R.string.space_check_normal_unavailable))
                        }
                    }
                }
                is BrowserOrdinarySpaceResult.Estimate -> {
                    val quote = ordinary.quote
                    val sourceActor = spaceActorLabel(ordinary.sourceMode)
                    if (sourceActor != null) SpaceCheckDetail(stringResource(R.string.space_check_source_mode, sourceActor))
                    if (quote.hasIdenticalSharedRows()) {
                        // The same conservative requirement was charged to both
                        // views. Render it once; never sum their free capacities.
                        OrdinarySpaceVolume(stringResource(R.string.space_check_combined_volume), quote.destination)
                    } else {
                        OrdinarySpaceVolume(stringResource(R.string.space_check_destination_volume), quote.destination)
                        quote.staging?.let { row ->
                            OrdinarySpaceVolume(stringResource(R.string.space_check_cache_volume), row)
                        }
                    }
                    if (quote.sharedUpperBound) {
                        SpaceCheckDetail(stringResource(R.string.space_check_shared_note_short))
                    }
                    if (ordinary.cacheScratchUnknown) {
                        SpaceCheckDetail(stringResource(R.string.space_check_scratch_unknown))
                    } else if (ordinary.packedSourceBytes == null && ordinary.declaredBytes == null) {
                        SpaceCheckDetail(stringResource(R.string.space_check_metadata_unavailable))
                    } else if (quote.destination.requiredBytes == null ||
                        quote.staging?.let { it.requiredBytes == null } == true
                    ) {
                        SpaceCheckDetail(stringResource(R.string.space_check_requirement_unknown))
                    }
                }
            }
            if (moltSupported) {
                Text(stringResource(R.string.low_space_check_label_low), style = MaterialTheme.typography.titleSmall)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        when {
                            moltExpired -> SpaceCheckDetail(stringResource(R.string.bridge_stale))
                            moltBudgetUnavailable -> SpaceCheckDetail(stringResource(R.string.space_check_capacity_unknown))
                            plan == null -> {
                                SpaceCheckDetail(stringResource(R.string.space_check_scanning))
                                SpaceMetricRow(stringResource(R.string.space_check_need), PLACEHOLDER_METRIC)
                                SpaceMetricRow(stringResource(R.string.space_check_free), PLACEHOLDER_METRIC, emphasize = true)
                            }
                            !plan.eligible -> SpaceCheckDetail(stringResource(lowSpaceFailureRes(plan.failure)))
                            else -> {
                                val fallback = plan.copyFallbackRequiredBytes > plan.lowSpaceRequiredBytes
                                val shortfall = (plan.lowSpaceRequiredBytes - plan.availableBytes).coerceAtLeast(0L)
                                SpaceCheckDetail(stringResource(R.string.low_space_check_contents,
                                    pluralStringResource(R.plurals.browser_pull_files, plan.fileCount, plan.fileCount),
                                    pluralStringResource(R.plurals.browser_pull_folders, plan.dirCount, plan.dirCount)))
                                SpaceMetricRow(stringResource(R.string.space_check_need), formatBytes(plan.lowSpaceRequiredBytes))
                                if (fallback) SpaceMetricRow(
                                    stringResource(R.string.low_space_check_label_copy_fallback),
                                    formatBytes(plan.copyFallbackRequiredBytes)
                                )
                                SpaceMetricRow(
                                    stringResource(R.string.space_check_free),
                                    formatBytes(plan.availableBytes),
                                    emphasize = true
                                )
                                if (shortfall > 0L) SpaceMetricRow(
                                    stringResource(R.string.space_check_shortfall),
                                    formatBytes(shortfall),
                                    valueColor = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
                if (plan?.eligible == true && plan.copyFallbackRequiredBytes > plan.lowSpaceRequiredBytes) {
                    SpaceCheckDetail(stringResource(R.string.low_space_check_copy_fallback_note))
                }
            }
            SpaceCheckDetail(stringResource(R.string.low_space_check_estimate_note))
        }
    }
}

/** Natural height: scroll only when the dialog actually reaches its window bounds. */
@Composable
internal fun SpaceCheckViewport(
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        // The dialog window wraps its content. Do not interpolate viewport
        // height: native WindowManager would recenter on every frame.
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

/** Reserve only the indicator's own height, including while it fades out. No prior estimate is retained. */
@Composable
internal fun SpaceCheckLoadingIndicator(scanning: Boolean) {
    val loadingAlpha by animateFloatAsState(
        targetValue = if (scanning) 1f else 0f,
        animationSpec = KArchiverMotion.fastFade,
        label = "spaceRefresh"
    )
    if (loadingAlpha > 0f) {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).alpha(loadingAlpha))
    } else {
        Spacer(Modifier.height(2.dp))
    }
}

/** One footer row, including Back, so narrow dialogs do not stack a second action row. */
@Composable
internal fun SpaceCheckActions(
    onBack: () -> Unit,
    onChooseFolder: () -> Unit,
    refreshEnabled: Boolean,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.bridge_back)) }
        TextButton(
            modifier = Modifier.weight(1f),
            onClick = onChooseFolder
        ) {
            Text(stringResource(R.string.bridge_choose_folder),
                textAlign = TextAlign.Center)
        }
        SpaceCheckRefreshButton(enabled = refreshEnabled, onClick = onRefresh)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpaceCheckRefreshButton(
    enabled: Boolean,
    onClick: () -> Unit
) {
    val label = stringResource(R.string.bridge_refresh)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState()
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(AppSymbols.Refresh, contentDescription = label, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun SpaceCheckDetail(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun spaceActorLabel(actor: String?): String? = when (actor?.substringBefore(':')) {
    "root" -> stringResource(R.string.space_check_actor_root)
    "shizuku" -> stringResource(R.string.space_check_actor_shizuku)
    "nightzuku" -> stringResource(R.string.space_check_actor_nightzuku)
    else -> null
}

@Composable
private fun OrdinarySpaceVolume(title: String, row: OrdinarySpaceRow) {
    val actor = spaceActorLabel(row.actor)
    val need = row.requiredBytes
    val free = row.availableBytes
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (actor == null) title else "$title · $actor", style = MaterialTheme.typography.labelLarge)
            SpaceMetricRow(stringResource(R.string.space_check_need),
                need?.let { formatBytes(it) } ?: stringResource(R.string.browser_unknown))
            if (free != null) {
                SpaceMetricRow(stringResource(R.string.space_check_free), formatBytes(free), emphasize = true)
                if (need != null && need > free) SpaceMetricRow(
                    stringResource(R.string.space_check_shortfall), formatBytes(need - free),
                    valueColor = MaterialTheme.colorScheme.error
                )
            } else {
                SpaceCheckDetail(stringResource(R.string.space_check_capacity_unknown))
            }
        }
    }
}

@Composable
internal fun UnifiedSpaceAndLowSpaceCard(
    canCheckSpace: Boolean,
    showLowSpaceToggle: Boolean,
    lowSpaceToggleEnabled: Boolean,
    plan: LowSpacePlan?,
    lowSpaceEnabled: Boolean,
    onToggleLowSpace: (Boolean) -> Unit,
    onOpenSpaceCheck: () -> Unit,
    hasPendingJob: Boolean,
    pendingJobDone: Int,
    pendingJobTotal: Int,
    onResumePending: () -> Unit
) {
    // The disabled Molt segment is enough while preflight is pending. A progress
    // caption belongs in the explicit space check, not in a resizable option row.
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (canCheckSpace) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenSpaceCheck)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        AppSymbols.Storage,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.bridge_check_space),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.low_space_zip_space_card_default),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        AppSymbols.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            ExtractOptionVisibility(showLowSpaceToggle, animateBounds = false) {
                Column {
                    if (canCheckSpace) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                    }
                    val eligible = lowSpaceToggleEnabled && plan?.eligible == true
                    // Keep the Extract dialog compact using a single-line M3 segmented mode selector.
                    // Detailed savings, fallback cost, and notes live inside SPACE_CHECK.
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        SegmentedButton(
                            selected = !lowSpaceEnabled,
                            onClick = { onToggleLowSpace(false) },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            icon = {}
                        ) {
                            Text(
                                text = stringResource(R.string.low_space_zip_mode_standard),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        SegmentedButton(
                            selected = lowSpaceEnabled,
                            onClick = { onToggleLowSpace(true) },
                            enabled = eligible,
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            icon = {}
                        ) {
                            Text(
                                text = stringResource(R.string.low_space_zip_mode_low_space),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    val failure = plan?.takeUnless { it.eligible }?.failure
                    ExtractOptionVisibility(failure != null, animateBounds = false) {
                        Text(
                            text = failure?.let {
                                stringResource(R.string.low_space_zip_preflight_refused, stringResource(lowSpaceFailureRes(it)))
                            }.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp)
                        )
                    }
                    ExtractOptionVisibility(hasPendingJob, animateBounds = false) {
                        Column {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 14.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClick = onResumePending)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.low_space_zip_pending_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = "$pendingJobDone / $pendingJobTotal",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = onResumePending) {
                                    Text(stringResource(R.string.low_space_zip_resume))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// CUT_INTENT may record a future archive length, before the physical cut is confirmed.
@Composable
internal fun savedMoltStats(job: PendingLowSpaceJob): String =
    if (job.recoveryStage == MoltRecoveryStage.CUT_INTENT) {
        pluralStringResource(R.plurals.low_space_zip_pending_stats, job.filesTotal, job.filesDone, job.filesTotal)
    } else {
        pluralStringResource(R.plurals.low_space_zip_stats, job.filesTotal, job.filesDone, job.filesTotal, formatBytes(job.reclaimedBytes))
    }

@Composable
internal fun LowSpaceRunContent(
    progress: LowSpaceProgress?,
    result: LowSpaceRunResult?
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (result) {
            is LowSpaceRunResult.Completed -> {
                Text(
                    text = stringResource(R.string.low_space_zip_phase_done),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = pluralStringResource(
                        if (result.deletedEmptyZip) R.plurals.low_space_zip_done_deleted
                        else R.plurals.low_space_zip_done_kept,
                        result.filesExtracted,
                        result.filesExtracted,
                        formatBytes(result.bytesReclaimed)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is LowSpaceRunResult.Paused -> {
                Text(
                    text = stringResource(R.string.low_space_zip_phase_paused),
                    style = MaterialTheme.typography.titleSmall
                )
                if (result.filesTotal > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.low_space_zip_stats,
                            result.filesTotal,
                            result.filesDone,
                            result.filesTotal,
                            formatBytes(result.bytesReclaimed)
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            is LowSpaceRunResult.Failed -> {
                Text(
                    text = stringResource(R.string.low_space_zip_phase_failed),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    text = stringResource(lowSpaceFailureRes(result.failure)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (progress != null && progress.filesTotal > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.low_space_zip_stats,
                            progress.filesTotal,
                            progress.filesDone,
                            progress.filesTotal,
                            formatBytes(progress.reclaimedBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            null -> {
                val p = progress ?: LowSpaceProgress(LowSpacePhase.SCANNING)
                val phaseRes = when (p.phase) {
                    LowSpacePhase.SCANNING -> R.string.low_space_zip_phase_scanning
                    LowSpacePhase.RECOVERING -> R.string.low_space_zip_phase_recovering
                    LowSpacePhase.EXTRACTING -> R.string.low_space_zip_phase_extracting
                    LowSpacePhase.SHRINKING -> R.string.low_space_zip_phase_shrinking
                    LowSpacePhase.CLEANING -> R.string.low_space_zip_phase_cleaning
                    LowSpacePhase.COMPLETED -> R.string.low_space_zip_phase_done
                    LowSpacePhase.PAUSED -> R.string.low_space_zip_phase_paused
                    LowSpacePhase.FAILED -> R.string.low_space_zip_phase_failed
                }
                Text(stringResource(phaseRes), style = MaterialTheme.typography.titleSmall)
                if (p.currentEntry.isNotEmpty()) {
                    Text(
                        text = p.currentEntry,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (p.bytesTotal > 0L || p.filesTotal > 0) {
                    LinearProgressIndicator(
                        progress = { p.fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (p.filesTotal > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.low_space_zip_stats,
                            p.filesTotal,
                            p.filesDone,
                            p.filesTotal,
                            formatBytes(p.reclaimedBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (p.availableBytes > 0L) {
                    Text(
                        text = stringResource(R.string.low_space_zip_free_now, formatBytes(p.availableBytes)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

internal fun lowSpaceFailureRes(failure: LowSpaceFailure?): Int = when (failure) {
    LowSpaceFailure.ENCRYPTED -> R.string.low_space_zip_err_encrypted
    LowSpaceFailure.PASSWORD_REQUIRED -> R.string.low_space_zip_err_password_required
    LowSpaceFailure.WRONG_PASSWORD -> R.string.low_space_zip_err_wrong_password
    LowSpaceFailure.UNSUPPORTED_ENCRYPTION -> R.string.low_space_zip_err_unsupported_encryption
    LowSpaceFailure.MULTI_VOLUME -> R.string.low_space_zip_err_multi_volume
    LowSpaceFailure.UNSUPPORTED_METHOD -> R.string.low_space_zip_err_method
    LowSpaceFailure.NON_CONTIGUOUS -> R.string.low_space_zip_err_non_contiguous
    LowSpaceFailure.SYMLINK -> R.string.low_space_zip_err_symlink
    LowSpaceFailure.UNSAFE_PATH -> R.string.low_space_zip_err_unsafe_path
    LowSpaceFailure.UNSAFE_DESTINATION -> R.string.low_space_zip_err_destination_path
    LowSpaceFailure.UNSAFE_STAGING -> R.string.low_space_zip_err_staging_path
    LowSpaceFailure.RECOVERY_PATH_CONFLICT -> R.string.low_space_zip_err_recovery_path_conflict
    LowSpaceFailure.UNSUPPORTED_ENTRY -> R.string.low_space_zip_err_unsupported_entry
    LowSpaceFailure.DUPLICATE_PATH -> R.string.low_space_zip_err_duplicate
    LowSpaceFailure.EMPTY -> R.string.low_space_zip_err_empty
    LowSpaceFailure.OVERWRITE_CONFLICT -> R.string.low_space_zip_err_conflict
    LowSpaceFailure.INSUFFICIENT_SPACE -> R.string.low_space_zip_err_space
    LowSpaceFailure.SOURCE_CHANGED -> R.string.low_space_zip_err_changed
    LowSpaceFailure.VERIFY_FAILED -> R.string.low_space_zip_err_verify
    LowSpaceFailure.RATIO_LIMIT_EXCEEDED -> R.string.low_space_zip_err_ratio_limit
    LowSpaceFailure.PUNCH_HOLE_UNSUPPORTED -> R.string.low_space_zip_err_punch_hole
    LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED -> R.string.low_space_zip_err_solid
    LowSpaceFailure.JOURNAL_CORRUPT -> R.string.low_space_zip_err_journal
    LowSpaceFailure.JOB_PENDING -> R.string.low_space_zip_err_job_pending
    LowSpaceFailure.ARCHIVE_SERVICE_BUSY -> R.string.low_space_zip_err_service_busy
    LowSpaceFailure.STAGING_EVIDENCE_LIMIT -> R.string.low_space_zip_err_staging_limit
    LowSpaceFailure.DIFFERENT_VOLUME -> R.string.low_space_zip_err_different_volume
    LowSpaceFailure.NOT_ZIP, LowSpaceFailure.BAD_FORMAT -> R.string.low_space_zip_err_not_zip
    LowSpaceFailure.ACCESS_UNAVAILABLE -> R.string.low_space_zip_err_access_unavailable
    else -> R.string.low_space_zip_err_io
}
