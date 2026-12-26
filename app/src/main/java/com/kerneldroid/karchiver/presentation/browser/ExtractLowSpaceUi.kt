package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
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
import java.io.File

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
    plan: LowSpacePlan?,
    onRefresh: () -> Unit
) {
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
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = destination.absolutePath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (plan != null && plan.eligible) {
                        val badges = buildList {
                            if (plan.usesZip64) add("ZIP64")
                            if (plan.requiresPassword) add(stringResource(R.string.word_password))
                        }.joinToString(" · ")
                        Text(
                            text = stringResource(R.string.low_space_check_contents, plan.fileCount, plan.dirCount) +
                                if (badges.isNotEmpty()) " · $badges" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                        )
                    }
                }
            }
        }
        when {
            plan == null -> {
                Text(
                    stringResource(R.string.bridge_checking),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            !plan.eligible -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(lowSpaceFailureRes(plan.failure)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
            else -> {
                val hasCopyFallback = plan.copyFallbackRequiredBytes > plan.lowSpaceRequiredBytes
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SpaceMetricRow(
                            label = stringResource(R.string.low_space_check_label_normal),
                            value = formatBytes(plan.normalRequiredBytes)
                        )
                        SpaceMetricRow(
                            label = stringResource(R.string.low_space_check_label_low),
                            value = formatBytes(plan.lowSpaceRequiredBytes),
                            labelColor = MaterialTheme.colorScheme.primary,
                            valueColor = MaterialTheme.colorScheme.primary,
                            emphasize = true
                        )
                        if (hasCopyFallback) {
                            SpaceMetricRow(
                                label = stringResource(R.string.low_space_check_label_copy_fallback),
                                value = formatBytes(plan.copyFallbackRequiredBytes),
                                valueColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (plan.savedPeakBytes > 0L) {
                            SpaceMetricRow(
                                label = stringResource(R.string.low_space_check_label_saved),
                                value = formatBytes(plan.savedPeakBytes),
                                labelColor = MaterialTheme.colorScheme.tertiary,
                                valueColor = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SpaceMetricRow(
                            label = stringResource(R.string.low_space_check_label_available),
                            value = formatBytes(plan.availableBytes),
                            labelColor = MaterialTheme.colorScheme.onSurface,
                            valueColor = MaterialTheme.colorScheme.onSurface,
                            emphasize = true
                        )
                    }
                }
                val (verdictText, bannerBg, bannerFg, verdictIcon) = when {
                    plan.fitsNormally -> Quadruple(
                        stringResource(R.string.low_space_check_fits_normal),
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.onPrimaryContainer,
                        AppSymbols.CheckCircle
                    )
                    plan.fitsLowSpace -> Quadruple(
                        stringResource(R.string.low_space_check_fits_low_only),
                        MaterialTheme.colorScheme.tertiaryContainer,
                        MaterialTheme.colorScheme.onTertiaryContainer,
                        AppSymbols.Info
                    )
                    else -> Quadruple(
                        stringResource(
                            R.string.low_space_check_short,
                            formatBytes((plan.lowSpaceRequiredBytes - plan.availableBytes).coerceAtLeast(0L))
                        ),
                        MaterialTheme.colorScheme.errorContainer,
                        MaterialTheme.colorScheme.onErrorContainer,
                        AppSymbols.Warning
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bannerBg,
                    contentColor = bannerFg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(verdictIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = verdictText,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.low_space_check_estimate_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 2.dp)
                )
                if (hasCopyFallback) {
                    Text(
                        text = stringResource(R.string.low_space_check_copy_fallback_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp)
                    )
                }
            }
        }
        if (plan != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onRefresh) {
                    Icon(AppSymbols.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.bridge_refresh))
                }
            }
        }
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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
                        tint = when {
                            plan != null && plan.eligible && !plan.fitsNormally && plan.fitsLowSpace -> MaterialTheme.colorScheme.tertiary
                            plan != null && plan.eligible && !plan.fitsLowSpace -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.bridge_check_space),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val summary = when {
                            plan == null -> stringResource(R.string.low_space_zip_space_card_checking)
                            plan.eligible && lowSpaceEnabled -> stringResource(
                                R.string.low_space_zip_space_compact,
                                formatBytes(plan.lowSpaceRequiredBytes),
                                formatBytes(plan.availableBytes)
                            )
                            plan.eligible && !plan.fitsNormally && plan.fitsLowSpace -> stringResource(
                                R.string.low_space_zip_space_fits_low_compact,
                                formatBytes(plan.availableBytes)
                            )
                            plan.eligible && !plan.fitsLowSpace -> stringResource(
                                R.string.low_space_zip_space_short_compact,
                                formatBytes((plan.lowSpaceRequiredBytes - plan.availableBytes).coerceAtLeast(0L)),
                                formatBytes(plan.availableBytes)
                            )
                            plan.eligible -> stringResource(
                                R.string.low_space_zip_space_compact,
                                formatBytes(plan.normalRequiredBytes),
                                formatBytes(plan.availableBytes)
                            )
                            else -> stringResource(lowSpaceFailureRes(plan.failure))
                        }
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                plan != null && plan.eligible && !plan.fitsLowSpace -> MaterialTheme.colorScheme.error
                                plan != null && plan.eligible && !plan.fitsNormally && plan.fitsLowSpace -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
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
            ExtractOptionVisibility(showLowSpaceToggle) {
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
                    ExtractOptionVisibility(hasPendingJob) {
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
        stringResource(R.string.low_space_zip_pending_stats, job.filesDone, job.filesTotal)
    } else {
        stringResource(R.string.low_space_zip_stats, job.filesDone, job.filesTotal, formatBytes(job.reclaimedBytes))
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
                    text = stringResource(
                        if (result.deletedEmptyZip) R.string.low_space_zip_done_deleted
                        else R.string.low_space_zip_done_kept,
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
                        text = stringResource(
                            R.string.low_space_zip_stats,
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
                        text = stringResource(
                            R.string.low_space_zip_stats,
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
                        text = stringResource(
                            R.string.low_space_zip_stats,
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
    else -> R.string.low_space_zip_err_io
}
