@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.processes

import com.kerneldroid.karchiver.presentation.browser.savedMoltStats
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.Icon

import com.kerneldroid.karchiver.data.formatBytes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.archive.ArchiveTask
import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.LowSpaceDiscardResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.parseMoltVolumeIdentity
import com.kerneldroid.karchiver.data.lowspace.quarantineConfirmedMoltRecovery
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.RoundedTopScaffold
import com.kerneldroid.karchiver.presentation.components.SectionHeader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun kindIcon(kind: TaskKind): AppSymbol = when (kind) {
    TaskKind.EXTRACT -> AppSymbols.FolderOpen
    TaskKind.COMPRESS -> AppSymbols.Archive
    TaskKind.COPY -> AppSymbols.ContentCopy
    TaskKind.MOVE -> AppSymbols.ContentCut
}

@StringRes
private fun activeStatusRes(status: TaskStatus): Int = when (status) {
    TaskStatus.RUNNING -> R.string.archive_status_running
    else -> R.string.archive_status_queued
}

@StringRes
private fun finishedStatusRes(status: TaskStatus): Int = when (status) {
    TaskStatus.DONE -> R.string.archive_status_done
    TaskStatus.FAILED -> R.string.archive_status_failed
    TaskStatus.PAUSED -> R.string.low_space_zip_phase_paused
    else -> R.string.archive_status_cancelled
}

private fun finishedStatusIcon(status: TaskStatus): AppSymbol = when (status) {
    TaskStatus.DONE -> AppSymbols.CheckCircle
    TaskStatus.FAILED -> AppSymbols.ErrorOutline
    else -> AppSymbols.Cancel
}

@Composable
internal fun LiveProcesses(
    onBack: () -> Unit,
    barLifted: Boolean,
    modifier: Modifier,
    actions: @Composable () -> Unit = {},
    onOpenMoltRecovery: (PendingLowSpaceJob) -> Unit = {},
    onOpenSavedMoltRecovery: (QuarantinedLowSpaceJob) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by TaskManager.tasks.collectAsStateWithLifecycle()
    val journalDir = remember(context) { context.applicationContext.moltPrivateJournalDirectory() }
    val engine = remember(journalDir) { LowSpaceZipEngine(journalDir) }
    val cooperativeActive = tasks.any { it.cooperativePause && it.isActive }
    var revision by remember { mutableIntStateOf(0) }
    var quarantineSnapshot by remember { mutableStateOf<LowSpacePendingStatus?>(null) }
    var quarantineInProgress by remember { mutableStateOf(false) }
    var quarantineError by remember { mutableStateOf<Int?>(null) }
    val recovery by produceState<ProcessesRecoverySnapshot?>(null, cooperativeActive, revision) {
        if (cooperativeActive || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) {
            value = null
            return@produceState
        }
        do {
            val snapshot = withContext(Dispatchers.IO) {
                val status = engine.pendingJobStatus()
                ProcessesRecoverySnapshot(
                    status,
                    if (status == LowSpacePendingStatus.None) engine.listQuarantinedJobs() else emptyList()
                )
            }
            value = snapshot
            if (snapshot.status != LowSpacePendingStatus.Busy) break
            delay(250L)
        } while (true)
    }
    ProcessesContent(
        onBack, barLifted, modifier, tasks, TaskManager::cancel,
        TaskManager::remove, TaskManager::clearFinished, actions,
        recovery = if (cooperativeActive || quarantineInProgress) null else recovery?.status,
        savedRecoveries = if (cooperativeActive || quarantineInProgress) emptyList() else recovery?.saved.orEmpty(),
        onOpenMoltRecovery = onOpenMoltRecovery,
        onOpenSavedMoltRecovery = onOpenSavedMoltRecovery,
        onQuarantineMoltRecovery = { quarantineSnapshot = it }
    )

    quarantineSnapshot?.let { confirmed ->
        AlertDialog(
            onDismissRequest = { quarantineSnapshot = null },
            title = { Text(stringResource(R.string.low_space_zip_quarantine_title)) },
            text = { Text(stringResource(R.string.low_space_zip_quarantine_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    quarantineSnapshot = null
                    quarantineInProgress = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                quarantineConfirmedMoltRecovery(engine, confirmed)
                            }
                            if (result is LowSpaceDiscardResult.Refused) {
                                quarantineError = when (result.failure) {
                                    LowSpaceFailure.ARCHIVE_SERVICE_BUSY -> R.string.low_space_zip_err_service_busy
                                    LowSpaceFailure.SOURCE_CHANGED -> R.string.low_space_zip_recovery_changed
                                    else -> R.string.low_space_zip_err_journal
                                }
                            }
                        } finally {
                            revision++
                            quarantineInProgress = false
                        }
                    }
                }) { Text(stringResource(R.string.low_space_zip_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { quarantineSnapshot = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
    quarantineError?.let { message ->
        AlertDialog(
            onDismissRequest = { quarantineError = null },
            title = { Text(stringResource(R.string.low_space_zip_err_journal)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = { quarantineError = null }) { Text(stringResource(R.string.action_ok)) }
            }
        )
    }
}

private data class ProcessesRecoverySnapshot(
    val status: LowSpacePendingStatus,
    val saved: List<QuarantinedLowSpaceJob>,
)

@Composable
internal fun ProcessesContent(
    onBack: () -> Unit,
    barLifted: Boolean,
    modifier: Modifier,
    tasks: List<ArchiveTask>,
    onCancel: (Long) -> Unit,
    onRemove: (Long) -> Unit,
    onClear: () -> Unit,
    actions: @Composable () -> Unit,
    recovery: LowSpacePendingStatus? = null,
    savedRecoveries: List<QuarantinedLowSpaceJob> = emptyList(),
    onOpenMoltRecovery: (PendingLowSpaceJob) -> Unit = {},
    onOpenSavedMoltRecovery: (QuarantinedLowSpaceJob) -> Unit = {},
    onQuarantineMoltRecovery: (LowSpacePendingStatus) -> Unit = {},
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val active = tasks.filter { it.isActive }
    val finished = tasks.filter { !it.isActive }
    val hasActiveRecovery = recovery is LowSpacePendingStatus.Pending || recovery is LowSpacePendingStatus.Unreadable
    val hasRecovery = hasActiveRecovery || savedRecoveries.isNotEmpty()

    RoundedTopScaffold(
        modifier = modifier,
        barLifted = barLifted,
        topBar = {
            TopAppBar(

                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent
                ),
                title = { Text(stringResource(R.string.archive_processes_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(AppSymbols.ArrowBack, stringResource(R.string.archive_back))
                    }
                },
                actions = {
                    actions()
                    if (finished.isNotEmpty()) {
                        IconButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.VirtualKey); onClear() }) {
                            Icon(AppSymbols.Close, stringResource(R.string.archive_clear_finished))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (active.isEmpty() && finished.isEmpty() && !hasRecovery) {
                ProcessesEmptyState()
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
                ) {
                    if (hasActiveRecovery) {
                        item(key = "molt-recovery") {
                            MoltRecoveryRow(checkNotNull(recovery), onOpenMoltRecovery, onQuarantineMoltRecovery)
                        }
                    }
                    if (savedRecoveries.isNotEmpty()) {
                        item(key = "saved-molt-header") {
                            SectionLabel(stringResource(R.string.low_space_zip_backup_recoveries), savedRecoveries.size)
                        }
                        itemsIndexed(savedRecoveries, key = { _, saved -> "saved-molt-${saved.id}" }) { _, saved ->
                            MoltRecoveryRow(
                                LowSpacePendingStatus.Pending(saved.job, discardCandidate = false),
                                onOpen = { onOpenSavedMoltRecovery(saved) },
                                onQuarantine = {},
                                isBackup = true
                            )
                        }
                    }
                    if (active.isNotEmpty()) {
                        item(key = "active-header") {
                            SectionLabel(stringResource(R.string.archive_section_active), active.size)
                        }
                        itemsIndexed(active, key = { _, task -> "active-${task.id}" }) { index, task ->
                            ActiveTaskRow(task, context, index, active.size, onCancel)
                        }
                    }
                    if (finished.isNotEmpty()) {
                        item(key = "finished-header") {
                            SectionLabel(stringResource(R.string.archive_section_finished), finished.size)
                        }
                        itemsIndexed(finished, key = { _, task -> "finished-${task.id}" }) { index, task ->
                            FinishedTaskRow(task, context, index, finished.size, onRemove)
                        }
                    }
                    item {
                        Spacer(Modifier.navigationBarsPadding())
                    }
                }
            }
        }
    }
}

@Composable
private fun MoltRecoveryRow(
    status: LowSpacePendingStatus,
    onOpen: (PendingLowSpaceJob) -> Unit,
    onQuarantine: (LowSpacePendingStatus) -> Unit,
    isBackup: Boolean = false,
) {
    val job = (status as? LowSpacePendingStatus.Pending)?.job
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(if (isBackup) R.string.low_space_zip_backup_recovery else R.string.low_space_zip_saved_recovery),
                style = MaterialTheme.typography.titleMedium
            )
            if (job == null) {
                Text(stringResource(R.string.low_space_zip_unreadable_recovery), style = MaterialTheme.typography.bodySmall)
                if ((status as? LowSpacePendingStatus.Unreadable)?.partialOutput == true) {
                    Text(
                        stringResource(R.string.low_space_zip_partial_recovery_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    TextButton(onClick = { onQuarantine(status) }) {
                        Text(stringResource(R.string.low_space_zip_quarantine_title))
                    }
                }
            } else {
                Text(
                    File(job.archivePath).name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    stringResource(
                        when {
                            job.finalCleanupAuthorized -> R.string.low_space_zip_finish_cleanup
                            job.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER -> R.string.low_space_zip_committed_stage
                            else -> R.string.low_space_zip_active_stage
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge
                )
                job.sourceIdentity?.let(::parseMoltVolumeIdentity)?.let { group ->
                    Text(
                        pluralStringResource(R.plurals.low_space_zip_split_recovery, group.inodes.size, group.inodes.size, File(job.archivePath).name),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(job.destDir, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    savedMoltStats(job),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (job.partialOutput) {
                    Text(
                        stringResource(R.string.low_space_zip_partial_recovery_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (job.bytesDoneExact) {
                    Text(
                        stringResource(R.string.low_space_zip_recovery_bytes, formatBytes(job.bytesDone)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = { onOpen(job) },
                    enabled = job.journalGeneration != null && File(job.archivePath).isAbsolute
                ) {
                    Text(stringResource(if (isBackup) R.string.low_space_zip_review_backup else R.string.low_space_zip_open_recovery))
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(title: String, count: Int) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        SectionHeader(title = title, count = count)
    }
}

@Composable
private fun ActiveTaskRow(
    task: ArchiveTask,
    context: android.content.Context,
    index: Int,
    count: Int,
    onCancel: (Long) -> Unit
) {
    val statusLabel = stringResource(activeStatusRes(task.status))
    val fraction = task.fraction
    SegmentedListItem(
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(kindIcon(task.kind), null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        },
        trailingContent = {
            if (task.cooperativePause) {
                TextButton(onClick = { onCancel(task.id) }) {
                    Text(stringResource(R.string.low_space_zip_pause))
                }
            } else {
                IconButton(onClick = { onCancel(task.id) }) {
                    Icon(AppSymbols.Close, stringResource(R.string.archive_cancel))
                }
            }
        }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.padding(start = 8.dp)
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            if (task.subtitle.isNotBlank()) {
                Text(
                    text = task.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(4.dp))
            if (fraction != null) {
                val animatedFraction by animateFloatAsState(
                    targetValue = fraction.coerceIn(0f, 1f),
                    animationSpec = if (LocalMicroAnimationsEnabled.current) ProgressIndicatorDefaults.ProgressAnimationSpec else snap(),
                    label = "taskProgress"
                )
                LinearWavyProgressIndicator(
                    progress = { animatedFraction },
                    modifier = Modifier.fillMaxWidth()
                )
                val doneStr = formatBytes(task.done)
                val totalStr = formatBytes(task.total)
                var sizeText = context.resources.getString(R.string.archive_progress_of, doneStr, totalStr)
                if (!task.speedText.isNullOrBlank()) {
                    sizeText = context.resources.getString(R.string.archive_progress_detail, sizeText, task.speedText)
                }
                if (!task.etaText.isNullOrBlank()) {
                    sizeText = context.resources.getString(R.string.archive_progress_detail, sizeText, task.etaText)
                }
                Text(
                    text = sizeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            } else {
                LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun FinishedTaskRow(
    task: ArchiveTask,
    context: android.content.Context,
    index: Int,
    count: Int,
    onRemove: (Long) -> Unit
) {
    val statusLabel = stringResource(finishedStatusRes(task.status))
    val (badgeBg, badgeFg) = when (task.status) {
        TaskStatus.DONE -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        TaskStatus.FAILED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val sizeSuffix = if (task.total > 0L) formatBytes(task.total) else null
    val subtitleLine = listOfNotNull(task.subtitle.takeIf { it.isNotBlank() }, sizeSuffix).joinToString(" • ")
    SegmentedListItem(
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        leadingContent = {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(badgeBg, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(finishedStatusIcon(task.status), null, tint = badgeFg)
            }
        },
        trailingContent = {
            IconButton(onClick = { onRemove(task.id) }) {
                Icon(AppSymbols.Close, stringResource(R.string.archive_remove))
            }
        }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = badgeBg,
                    modifier = Modifier.padding(start = 8.dp)
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            if (subtitleLine.isNotEmpty()) {
                Text(
                    text = subtitleLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (task.status == TaskStatus.FAILED && !task.message.isNullOrBlank()) {
                Text(
                    text = task.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ProcessesEmptyState() {
    EmptyStateView(
        symbol = AppSymbols.CheckCircle,
        title = stringResource(R.string.archive_no_tasks),
        subtitle = stringResource(R.string.archive_no_tasks_hint),
        filled = false
    )
}
