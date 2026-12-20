package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.Build
import android.os.Environment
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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.lowspace.AndroidLowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.LowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.LowSpaceDiscardResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessOutcome
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessRunner
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRecoveryResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import com.kerneldroid.karchiver.data.space.LocalVolume
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.data.space.inspectLocalArchive
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ExtractDialogEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

internal enum class ExtractDest { HERE, NEW_FOLDER, CUSTOM }
private enum class ExtractDialogMode { OPTIONS, SPACE_CHECK, LOW_SPACE_RUN, VERIFY }

internal fun buildSpaceCheckRequest(
    archive: File,
    destination: File,
    volumes: List<AppVolume>,
    forcedSaf: Set<String>,
    excludedRoots: List<File>,
    elevationMode: String,
    activeTaskCount: Int
): SpaceCheckRequest {
    val requiresElevation = elevationMode != "off" && (
        isAndroidDataOrObbPath(archive.absolutePath) ||
            isAndroidSystemPath(archive.absolutePath) ||
            isAndroidDataOrObbPath(destination.absolutePath) ||
            isAndroidSystemPath(destination.absolutePath)
        )
    return SpaceCheckRequest(
        archive = archive,
        destination = destination,
        volumes = volumes.map { LocalVolume(it.id, it.root) },
        providerVolumes = forcedSaf,
        excludedRoots = excludedRoots,
        elevated = requiresElevation,
        activeWork = activeTaskCount > 0
    )
}

private val defaultInspectSpace: suspend (SpaceCheckRequest) -> SpaceCheckResult = ::inspectLocalArchive

@Composable
internal fun BrowserExtractFlows(
    vm: BrowserViewModel,
    currentDir: File,
    pendingExtract: File?,
    onPendingExtractChange: (File?) -> Unit,
    verify: VerifyUiState = VerifyUiState(),
    onInlineVerifyChange: (Boolean) -> Unit = {},
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    spaceCheckEnabled: Boolean = BuildConfig.BRIDGE_SPACE_CHECK,
    inspectSpace: suspend (SpaceCheckRequest) -> SpaceCheckResult = defaultInspectSpace
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val lowSpaceEnabled by remember(context) {
        SettingsRepository(context.applicationContext).settings.map { it.lowSpaceZipEnabled }
    }.collectAsStateWithLifecycle(initialValue = false)
    val lowSpaceJournalDir = context.applicationContext.noBackupFilesDir
    val lowSpaceEngine = remember(lowSpaceJournalDir) { createBrowserLowSpaceEngine(lowSpaceJournalDir) }
    val elevationMode by remember(vm) { vm.state.map { it.elevationMode } }
        .collectAsStateWithLifecycle(initialValue = "off")
    val storageVolumes by vm.volumes.collectAsStateWithLifecycle()
    val forcedProviderVolumes by vm.forcedSaf.collectAsStateWithLifecycle()

    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by remember(pendingExtract?.absolutePath) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by remember(pendingExtract?.absolutePath) { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var useLowSpaceMode by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var deleteEmptyZip by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var showFolderPicker by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }

    pendingExtract?.let { file ->
        var mode by remember(file.absolutePath) { mutableStateOf(ExtractDialogMode.OPTIONS) }
        var password by remember(file.absolutePath) { mutableStateOf("") }
        var verifyPassword by remember(file.absolutePath, verify.passwordUsed) { mutableStateOf("") }
        var lowSpaceProgress by remember(file.absolutePath) { mutableStateOf<LowSpaceProgress?>(null) }
        var lowSpaceResult by remember(file.absolutePath) { mutableStateOf<LowSpaceRunResult?>(null) }
        var lowSpaceTaskId by remember(file.absolutePath) { mutableStateOf<Long?>(null) }
        var activeLowSpaceDestination by remember(file.absolutePath) { mutableStateOf<File?>(null) }
        var activeSourceIdentity by remember(file.absolutePath) { mutableStateOf<String?>(null) }
        var pendingRefresh by remember(file.absolutePath) { mutableStateOf(0) }
        var confirmJournalQuarantine by remember(file.absolutePath) { mutableStateOf(false) }
        var chooseSavedRecovery by remember(file.absolutePath) { mutableStateOf(false) }
        var rollbackDestination by remember(file.absolutePath) { mutableStateOf<File?>(null) }
        var journalUpdating by remember(file.absolutePath) { mutableStateOf(false) }
        val isLowSpaceRunning = mode == ExtractDialogMode.LOW_SPACE_RUN && lowSpaceResult == null

        LaunchedEffect(mode) {
            onInlineVerifyChange(mode == ExtractDialogMode.VERIFY)
        }

        val deletionSnapshot by produceState<ArchiveDeletionPlan?>(null, file.absolutePath) {
            value = withContext(Dispatchers.IO) {
                if (isInsideCacheDir(context, file)) null else ArchiveDeletionPlan.capture(file)
            }
        }
        val deletionPlan = deletionSnapshot?.takeIf { it.selected == file }
        val extractBaseDir by produceState(
            initialValue = safeExtractBaseDirFast(context, file, currentDir),
            file.absolutePath,
            currentDir.absolutePath
        ) {
            value = withContext(Dispatchers.IO) { safeExtractBaseDir(context, file, currentDir) }
        }
        val newFolder = remember(extractBaseDir.absolutePath, file, elevationMode) {
            // Give protected sources a useful direct output on their emulated storage volume.
            // "Here" still means the source folder; it uses normal extraction if privileged.
            val parent = if (elevationMode in setOf("shizuku", "root") &&
                isAndroidDataOrObbPath(file.absolutePath)
            ) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) else extractBaseDir
            File(parent, safeExtractionFolderName(file.name))
        }
        val checkDestination = when (extractDest) {
            ExtractDest.HERE -> extractBaseDir
            ExtractDest.NEW_FOLDER -> newFolder
            ExtractDest.CUSTOM -> extractCustomDir
        }
        val isZip = file.name.endsWith(".zip", ignoreCase = true)
        val isLowSpaceArchive = isZip ||
            file.name.endsWith(".cbz", ignoreCase = true) ||
            file.name.endsWith(".tar", ignoreCase = true)
        val storageAccess by produceState<ExtractStorageAccess?>(
            null, file, checkDestination, storageVolumes, forcedProviderVolumes, elevationMode
        ) {
            val dest = checkDestination
            value = if (dest == null) null else withContext(Dispatchers.IO) {
                classifyExtractStorage(file, dest, storageVolumes, forcedProviderVolumes, elevationMode)
            }
        }
        val access = storageAccess?.takeIf {
            it.archive == file && it.destination == checkDestination && it.elevationMode == elevationMode
        }
        val needsExistingAccess = access?.route == LowSpaceRoute.NONE
        val expectsPrivilegedSource = access?.route == LowSpaceRoute.PRIVILEGED_SOURCE
        val canCheck = BuildConfig.BRIDGE_SPACE_CHECK && spaceCheckEnabled && Build.VERSION.SDK_INT >= 27 &&
            isLowSpaceArchive
        val lowSpaceAvailable = lowSpaceEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isLowSpaceArchive
        val showLowSpaceOption = lowSpaceAvailable && access?.route?.let { it != LowSpaceRoute.NONE } == true
        var spaceRefreshTick by remember(file.absolutePath, checkDestination?.absolutePath) { mutableStateOf(0) }
        LaunchedEffect(needsExistingAccess, expectsPrivilegedSource) {
            if (needsExistingAccess) useLowSpaceMode = false
            if (needsExistingAccess || expectsPrivilegedSource) extractDeleteAfter = false
            if (expectsPrivilegedSource) deleteEmptyZip = false
        }

        val inspectedLowSpacePlan by produceState<RoutedLowSpacePlan?>(
            initialValue = null,
            file.absolutePath,
            checkDestination?.absolutePath,
            isLowSpaceArchive,
            canCheck,
            showLowSpaceOption,
            elevationMode,
            access,
            spaceRefreshTick
        ) {
            val dest = checkDestination
            if (!isLowSpaceArchive || dest == null || (!canCheck && !showLowSpaceOption)) {
                value = null
                return@produceState
            }
            value = withContext(Dispatchers.IO) {
                val current = classifyExtractStorage(
                    file, dest, vm.volumes.value, vm.forcedSaf.value, vm.state.value.elevationMode
                )
                if (current.elevationMode != elevationMode) return@withContext null
                val plan = withBrowserLowSpaceEngine(current, lowSpaceJournalDir, writable = false) { engine, source, _ ->
                    engine.inspect(source, dest).copy(archive = file)
                } ?: LowSpacePlan(
                    archive = file, destDir = dest, eligible = false, failure = LowSpaceFailure.IO_ERROR
                )
                RoutedLowSpacePlan(current, plan)
            }
        }

        // produceState retains its previous value until the next scan finishes.
        val lowSpacePlan = inspectedLowSpacePlan?.takeIf { it.access == access }?.plan
        val recovery by produceState<ExtractRecovery?>(null, file, lowSpaceAvailable, lowSpaceResult, pendingRefresh) {
            value = if (!lowSpaceAvailable) null else withContext(Dispatchers.IO) {
                val status = lowSpaceEngine.pendingJobStatus()
                ExtractRecovery(
                    file,
                    file.canonicalPathOrNull(),
                    status,
                    if (status == LowSpacePendingStatus.None) lowSpaceEngine.listQuarantinedJobs(file) else emptyList()
                )
            }
        }
        val selectedRecovery = recovery?.takeIf { it.selected == file }
        val pendingStatus = selectedRecovery?.status
        val savedRecoveries = selectedRecovery?.saved.orEmpty()
        val pendingJob = (pendingStatus as? LowSpacePendingStatus.Pending)?.job
        val pendingForThis = pendingJob != null && pendingJob.archivePath == recovery?.selectedCanonical
        val canQuarantine = pendingStatus is LowSpacePendingStatus.Pending ||
            pendingStatus is LowSpacePendingStatus.Unreadable

        if (confirmJournalQuarantine) {
            val recoveryError = stringResource(R.string.low_space_zip_err_journal)
            AlertDialog(
                onDismissRequest = { confirmJournalQuarantine = false },
                title = { Text(stringResource(R.string.low_space_zip_quarantine_title)) },
                text = { Text(stringResource(R.string.low_space_zip_quarantine_detail)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmJournalQuarantine = false
                        journalUpdating = true
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) { lowSpaceEngine.quarantinePendingJob() }
                                pendingRefresh++
                                if (result is LowSpaceDiscardResult.Refused) snackbar.showSnackbar(recoveryError)
                            } finally {
                                journalUpdating = false
                            }
                        }
                    }) { Text(stringResource(R.string.low_space_zip_discard)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmJournalQuarantine = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        rollbackDestination?.let { dest ->
            AlertDialog(
                onDismissRequest = { rollbackDestination = null },
                title = { Text(stringResource(R.string.low_space_zip_rollback_title)) },
                text = { Text(stringResource(R.string.low_space_zip_rollback_detail)) },
                confirmButton = {
                    TextButton(onClick = {
                        rollbackDestination = null
                        journalUpdating = true
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    val current = classifyExtractStorage(
                                        file, dest, vm.volumes.value, vm.forcedSaf.value, vm.state.value.elevationMode
                                    )
                                    if (current.elevationMode != elevationMode) return@withContext recoveryUnavailable()
                                    withBrowserLowSpaceEngine(
                                        current, lowSpaceJournalDir, writable = true,
                                        expectedIdentity = pendingJob?.sourceIdentity
                                    ) { engine, source, _ -> engine.rollbackPendingCut(source, dest) }
                                        ?: recoveryUnavailable()
                                }
                                pendingRefresh++
                                val message = when (result) {
                                    LowSpaceRecoveryResult.RolledBack -> R.string.low_space_zip_rollback_done
                                    is LowSpaceRecoveryResult.Refused -> lowSpaceFailureRes(result.failure)
                                    is LowSpaceRecoveryResult.Activated -> R.string.low_space_zip_err_journal
                                }
                                if (result == LowSpaceRecoveryResult.RolledBack) vm.refresh()
                                snackbar.showSnackbar(context.getString(message))
                            } finally {
                                journalUpdating = false
                            }
                        }
                    }) { Text(stringResource(R.string.low_space_zip_rollback_title)) }
                },
                dismissButton = {
                    TextButton(onClick = { rollbackDestination = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        if (chooseSavedRecovery && savedRecoveries.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { chooseSavedRecovery = false },
                title = { Text(stringResource(R.string.low_space_zip_restore_saved)) },
                text = {
                    Column(
                        modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            stringResource(R.string.low_space_zip_restore_saved_detail),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        for (saved in savedRecoveries) {
                            TextButton(
                                onClick = {
                                    chooseSavedRecovery = false
                                    journalUpdating = true
                                    scope.launch {
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                val dest = File(saved.job.destDir)
                                                val current = classifyExtractStorage(
                                                    file, dest, vm.volumes.value, vm.forcedSaf.value, vm.state.value.elevationMode
                                                )
                                                if (current.elevationMode != elevationMode) return@withContext recoveryUnavailable()
                                                withBrowserLowSpaceEngine(
                                                    current, lowSpaceJournalDir, writable = false,
                                                    expectedIdentity = saved.job.sourceIdentity
                                                ) { engine, source, _ ->
                                                    engine.activateQuarantinedJob(saved.id, source, dest)
                                                } ?: recoveryUnavailable()
                                            }
                                            pendingRefresh++
                                            val message = when (result) {
                                                is LowSpaceRecoveryResult.Activated -> R.string.low_space_zip_restore_saved_ready
                                                is LowSpaceRecoveryResult.Refused -> lowSpaceFailureRes(result.failure)
                                                LowSpaceRecoveryResult.RolledBack -> R.string.low_space_zip_err_journal
                                            }
                                            snackbar.showSnackbar(context.getString(message))
                                        } finally {
                                            journalUpdating = false
                                        }
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        saved.job.destDir,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        stringResource(
                                            R.string.low_space_zip_stats,
                                            saved.job.filesDone,
                                            saved.job.filesTotal,
                                            formatBytes(saved.job.reclaimedBytes)
                                        ),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { chooseSavedRecovery = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        fun launchLowSpace(dest: File, resumeOnly: Boolean = false, continuePaused: Boolean = false) {
            if (lowSpaceTaskId != null || journalUpdating) return
            val resumeIdentity = when {
                resumeOnly -> pendingJob?.sourceIdentity
                continuePaused -> activeSourceIdentity
                else -> null
            }
            activeLowSpaceDestination = dest
            if (!resumeOnly && !continuePaused) activeSourceIdentity = null
            val chosenPassword = password.toCharArray()
            val shouldDeleteEmpty = deleteEmptyZip
            val chosenElevation = elevationMode
            val currentVolumes = vm.volumes
            val currentForcedProviders = vm.forcedSaf
            val currentBrowserState = vm.state
            val initial = LowSpaceProgress(
                phase = if (resumeOnly) LowSpacePhase.RECOVERING else LowSpacePhase.SCANNING
            )
            val process = LowSpaceProcessRunner.start(
                title = "${context.getString(R.string.low_space_zip_toggle_title)}: ${file.name}",
                destination = dest.absolutePath,
                initial = initial,
                genericError = context.getString(R.string.low_space_zip_phase_failed),
                cleanup = { chosenPassword.fill('\u0000') },
                context = context.applicationContext,
            ) { onProgress, shouldPause ->
                var operationIdentity: String? = null
                val current = classifyExtractStorage(
                    file, dest, currentVolumes.value, currentForcedProviders.value, currentBrowserState.value.elevationMode
                )
                val res = if (shouldPause()) {
                    LowSpaceRunResult.Paused(0, 0, 0L)
                } else if (current.elevationMode != chosenElevation) {
                    LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, "Storage actor changed")
                } else withBrowserLowSpaceEngine(
                    current, lowSpaceJournalDir, writable = true, expectedIdentity = resumeIdentity
                ) { engine, source, identity ->
                    operationIdentity = identity
                    if (resumeOnly) {
                        engine.resumePendingJob(
                            onProgress = onProgress,
                            isCancelled = shouldPause,
                            password = chosenPassword,
                            expectedArchive = source,
                            expectedDestination = dest
                        )
                    } else {
                        engine.run(
                            archive = source,
                            destDir = dest,
                            deleteEmptyZip = shouldDeleteEmpty && current.route == LowSpaceRoute.DIRECT,
                            onProgress = onProgress,
                            isCancelled = shouldPause,
                            password = chosenPassword
                        )
                    }
                } ?: LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, "Authorized storage actor is unavailable")
                LowSpaceProcessOutcome(res, operationIdentity)
            }

            lowSpaceTaskId = process.id
            lowSpaceResult = null
            lowSpaceProgress = initial
            mode = ExtractDialogMode.LOW_SPACE_RUN
            scope.launch {
                val watch = launch { process.progress.collect { lowSpaceProgress = it } }
                try {
                    val finished = process.outcome.await()
                    if (finished.sourceIdentity != null) activeSourceIdentity = finished.sourceIdentity
                    lowSpaceResult = finished.result
                    if (finished.result is LowSpaceRunResult.Completed || finished.result is LowSpaceRunResult.Paused) {
                        vm.refresh()
                    }
                } finally {
                    watch.cancel()
                    lowSpaceTaskId = null
                }
            }
        }

        if (showFolderPicker) {
            return@let
        }

        val showSpaceCheck = mode == ExtractDialogMode.SPACE_CHECK && canCheck && checkDestination != null
        val spaceRequest = if (showSpaceCheck) {
            val roots by vm.volumes.collectAsStateWithLifecycle()
            val forced by vm.forcedSaf.collectAsStateWithLifecycle()
            val state by vm.state.collectAsStateWithLifecycle()
            val active by vm.activeTaskCount.collectAsStateWithLifecycle()
            buildSpaceCheckRequest(
                archive = file,
                destination = checkDestination,
                volumes = roots,
                forcedSaf = forced,
                excludedRoots = listOfNotNull(vm.repository.tempDir, File(context.applicationInfo.dataDir)),
                elevationMode = state.elevationMode,
                activeTaskCount = active
            )
        } else {
            null
        }

        val isVerifyBusy = mode == ExtractDialogMode.VERIFY && verify.isLoading
        val verifyReport = verify.report
        val verifyError = verify.error
        val needsVerifyPassword = mode == ExtractDialogMode.VERIFY && !isVerifyBusy &&
            ((verifyReport?.passwordRequired == true) ||
                verifyError == R.string.browser_password_required || verifyError == R.string.browser_wrong_password)

        AlertDialog(
            onDismissRequest = {
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> mode = ExtractDialogMode.OPTIONS
                    ExtractDialogMode.VERIFY -> {
                        if (!isVerifyBusy) {
                            vm.closeVerify()
                            onInlineVerifyChange(false)
                            onPendingExtractChange(null)
                        }
                    }
                    ExtractDialogMode.LOW_SPACE_RUN -> {
                        if (!isLowSpaceRunning) {
                            onPendingExtractChange(null)
                        }
                    }
                    ExtractDialogMode.OPTIONS -> onPendingExtractChange(null)
                }
            },
            icon = {
                Icon(
                    when (mode) {
                        ExtractDialogMode.SPACE_CHECK -> AppSymbols.Storage
                        ExtractDialogMode.VERIFY -> when {
                            isVerifyBusy -> AppSymbols.Verified
                            verifyReport != null && verifyReport.ok -> AppSymbols.Verified
                            else -> AppSymbols.ErrorOutline
                        }
                        ExtractDialogMode.LOW_SPACE_RUN -> when (lowSpaceResult) {
                            is LowSpaceRunResult.Completed -> AppSymbols.CheckCircle
                            is LowSpaceRunResult.Failed -> AppSymbols.ErrorOutline
                            else -> AppSymbols.FolderZip
                        }
                        ExtractDialogMode.OPTIONS -> AppSymbols.FolderOpen
                    },
                    null
                )
            },
            title = {
                Text(
                    text = when (mode) {
                        ExtractDialogMode.SPACE_CHECK -> stringResource(R.string.bridge_check_space)
                        ExtractDialogMode.VERIFY -> if (isVerifyBusy) stringResource(R.string.browser_working_with_archive) else file.name
                        else -> file.name
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                AnimatedContent(
                    targetState = mode,
                    contentAlignment = Alignment.TopStart,
                    transitionSpec = {
                        if (KArchiverMotion.enabled) {
                            (fadeIn(animationSpec = tween(170, easing = ExtractDialogEasing)) togetherWith
                                fadeOut(animationSpec = tween(95)))
                                .using(SizeTransform(clip = true) { _, _ -> tween(210, easing = ExtractDialogEasing) })
                        } else {
                            (EnterTransition.None togetherWith ExitTransition.None)
                                .using(SizeTransform(clip = true) { _, _ -> snap() })
                        }
                    },
                    label = "extractDialogMode"
                ) { activeMode ->
                    when (activeMode) {
                        ExtractDialogMode.SPACE_CHECK -> {
                            val dest = checkDestination
                            if (inspectSpace === defaultInspectSpace && dest != null) {
                                EngineSpaceCheckContent(
                                    destination = dest,
                                    plan = lowSpacePlan,
                                    onRefresh = { spaceRefreshTick++ }
                                )
                            } else if (spaceRequest != null) {
                                SpaceCheckContent(
                                    request = spaceRequest,
                                    onPauseDismiss = { mode = ExtractDialogMode.OPTIONS },
                                    inspect = inspectSpace
                                )
                            }
                        }

                        ExtractDialogMode.VERIFY -> {
                            VerifyDialogBody(
                                verify = verify,
                                isBusy = isVerifyBusy,
                                password = verifyPassword,
                                onPasswordChange = { verifyPassword = it },
                                onSubmitPassword = { entered ->
                                    verifyPassword = ""
                                    vm.verifyArchive(file, entered)
                                }
                            )
                        }

                        ExtractDialogMode.LOW_SPACE_RUN -> {
                            LowSpaceRunContent(
                                progress = lowSpaceProgress,
                                result = lowSpaceResult
                            )
                        }

                        ExtractDialogMode.OPTIONS -> {
                            Column(
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(stringResource(R.string.browser_destination), style = MaterialTheme.typography.labelLarge)
                                ExtractDestRow(
                                    selected = extractDest == ExtractDest.HERE,
                                    title = stringResource(R.string.browser_extract_here),
                                    subtitle = extractBaseDir.absolutePath,
                                    onSelect = { extractDest = ExtractDest.HERE }
                                )
                                ExtractDestRow(
                                    selected = extractDest == ExtractDest.NEW_FOLDER,
                                    title = stringResource(R.string.browser_new_folder),
                                    subtitle = newFolder.absolutePath,
                                    onSelect = { extractDest = ExtractDest.NEW_FOLDER }
                                )
                                ExtractDestRow(
                                    selected = extractDest == ExtractDest.CUSTOM,
                                    title = stringResource(R.string.browser_choose_folder),
                                    subtitle = extractCustomDir?.absolutePath ?: stringResource(R.string.browser_tap_to_pick_folder),
                                    onSelect = {
                                        extractDest = ExtractDest.CUSTOM
                                        showFolderPicker = true
                                    }
                                )

                                if (expectsPrivilegedSource) {
                                    val title = if (elevationMode == "root") {
                                        R.string.low_space_zip_via_uid_zero
                                    } else R.string.low_space_zip_via_shizuku
                                    Text(
                                        stringResource(title),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (lowSpacePlan?.eligible == false) {
                                        Text(
                                            stringResource(R.string.low_space_zip_privileged_not_ready),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else if (needsExistingAccess) {
                                    val routeText = when (elevationMode) {
                                        "shizuku" -> R.string.low_space_zip_use_shizuku
                                        "root" -> R.string.low_space_zip_use_root
                                        else -> R.string.low_space_zip_direct_only
                                    }
                                    Text(
                                        stringResource(routeText),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                // Single unified Material 3 card for space check + low-space mode (Beta).
                                if ((canCheck && checkDestination != null) || showLowSpaceOption) {
                                    Spacer(Modifier.height(2.dp))
                                    UnifiedSpaceAndLowSpaceCard(
                                        canCheckSpace = canCheck && checkDestination != null,
                                        showLowSpaceToggle = showLowSpaceOption,
                                        plan = lowSpacePlan,
                                        lowSpaceEnabled = useLowSpaceMode,
                                        onToggleLowSpace = { checked ->
                                            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                            useLowSpaceMode = checked
                                            if (checked) extractDeleteAfter = false
                                        },
                                        onOpenSpaceCheck = { mode = ExtractDialogMode.SPACE_CHECK },
                                        hasPendingJob = pendingForThis && !journalUpdating,
                                        pendingJobDone = pendingJob?.filesDone ?: 0,
                                        pendingJobTotal = pendingJob?.filesTotal ?: 0,
                                        onResumePending = {
                                            pendingJob?.let { launchLowSpace(File(it.destDir), resumeOnly = true) }
                                        }
                                    )
                                }

                                if (pendingForThis && !showLowSpaceOption && !journalUpdating && !isLowSpaceRunning) {
                                    TextButton(onClick = {
                                        pendingJob?.let { launchLowSpace(File(it.destDir), resumeOnly = true) }
                                    }) { Text(stringResource(R.string.low_space_zip_resume)) }
                                }
                                if (lowSpaceAvailable && pendingForThis && !journalUpdating &&
                                    ((pendingStatus as? LowSpacePendingStatus.Pending)?.discardCandidate == true ||
                                        pendingJob?.sourceIdentity?.let(::savedLowSpaceActor) != null)
                                ) {
                                    TextButton(onClick = { rollbackDestination = pendingJob?.destDir?.let(::File) }) {
                                        Text(stringResource(R.string.low_space_zip_rollback_title))
                                    }
                                }
                                if (lowSpaceAvailable && canQuarantine && !journalUpdating) {
                                    if (!pendingForThis) {
                                        Text(
                                            stringResource(R.string.low_space_zip_pending_blocked),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    TextButton(onClick = { confirmJournalQuarantine = true }) {
                                        Text(stringResource(R.string.low_space_zip_quarantine_title))
                                    }
                                }

                                if (lowSpaceAvailable && savedRecoveries.isNotEmpty() && !journalUpdating) {
                                    TextButton(onClick = { chooseSavedRecovery = true }) {
                                        Text(stringResource(R.string.low_space_zip_restore_saved))
                                    }
                                }

                                if (useLowSpaceMode && showLowSpaceOption && lowSpacePlan?.eligible == true) {
                                    if (!expectsPrivilegedSource) Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable {
                                                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                deleteEmptyZip = !deleteEmptyZip
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(checked = deleteEmptyZip, onCheckedChange = { deleteEmptyZip = it })
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.low_space_zip_delete_empty))
                                    }
                                    Text(
                                        text = stringResource(R.string.low_space_zip_confirm_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    )
                                } else {
                                    if (deletionPlan != null && access?.route == LowSpaceRoute.DIRECT) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .clickable {
                                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                    extractDeleteAfter = !extractDeleteAfter
                                                }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(checked = extractDeleteAfter, onCheckedChange = { extractDeleteAfter = it })
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(R.string.browser_delete_after_extraction))
                                        }
                                        if (extractDeleteAfter && deletionPlan.names.size > 1) {
                                            Text(
                                                text = deletionPlan.names.joinToString("\n"),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    PasswordField(
                                        value = password,
                                        onValueChange = { password = it },
                                        label = stringResource(R.string.browser_password_if_required)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> {
                        TextButton(onClick = { showFolderPicker = true }) {
                            Text(stringResource(R.string.bridge_choose_folder))
                        }
                    }
                    ExtractDialogMode.VERIFY -> {
                        when {
                            isVerifyBusy -> TextButton(onClick = {
                                vm.cancelArchiveOp()
                                onInlineVerifyChange(false)
                                mode = ExtractDialogMode.OPTIONS
                            }) { Text(stringResource(R.string.action_cancel)) }
                            needsVerifyPassword -> Button(
                                enabled = verifyPassword.isNotEmpty(),
                                onClick = {
                                    val entered = verifyPassword
                                    verifyPassword = ""
                                    vm.verifyArchive(file, entered)
                                }
                            ) { Text(stringResource(R.string.browser_verify_with_password)) }
                            else -> TextButton(onClick = {
                                vm.closeVerify()
                                onInlineVerifyChange(false)
                                onPendingExtractChange(null)
                            }) { Text(stringResource(R.string.action_ok)) }
                        }
                    }
                    ExtractDialogMode.LOW_SPACE_RUN -> {
                        when (lowSpaceResult) {
                            null -> TextButton(onClick = { lowSpaceTaskId?.let(TaskManager::cancel) }) {
                                Text(stringResource(R.string.low_space_zip_pause))
                            }
                            is LowSpaceRunResult.Paused -> Button(onClick = {
                                activeLowSpaceDestination?.let { dest ->
                                    launchLowSpace(dest, resumeOnly = pendingForThis, continuePaused = true)
                                }
                            }) { Text(stringResource(R.string.low_space_zip_resume)) }
                            is LowSpaceRunResult.Failed -> TextButton(onClick = {
                                mode = ExtractDialogMode.OPTIONS
                            }) { Text(stringResource(R.string.archive_back)) }
                            else -> TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_ok))
                            }
                        }
                    }
                    ExtractDialogMode.OPTIONS -> {
                        val destReady = extractDest != ExtractDest.CUSTOM || extractCustomDir != null
                        val lowReady = !useLowSpaceMode || (
                            showLowSpaceOption && lowSpacePlan?.eligible == true &&
                                pendingStatus == LowSpacePendingStatus.None && !journalUpdating &&
                                (!lowSpacePlan.requiresPassword || password.isNotEmpty())
                            )
                        Button(
                            enabled = destReady && lowReady && access != null,
                            onClick = {
                                val dest = when (extractDest) {
                                    ExtractDest.HERE -> extractBaseDir
                                    ExtractDest.NEW_FOLDER -> newFolder
                                    ExtractDest.CUSTOM -> extractCustomDir
                                } ?: return@Button
                                if (useLowSpaceMode) {
                                    if (!lowReady) return@Button
                                    launchLowSpace(dest, resumeOnly = false)
                                    return@Button
                                }
                                val chosenPassword = password
                                val isNewFolder = extractDest == ExtractDest.NEW_FOLDER
                                val deleteAfter = deletionPlan?.takeIf { extractDeleteAfter && access?.route == LowSpaceRoute.DIRECT }
                                onPendingExtractChange(null)
                                vm.startExtractTo(context, file, dest, chosenPassword) { r, resolvedDest ->
                                    val effectiveNewFolder = isNewFolder || resolvedDest.absolutePath != dest.absolutePath
                                    val err = r.exceptionOrNull()
                                    val pwKind = classifyPasswordError(err)
                                    if (pwKind != PasswordErrorKind.NONE) {
                                        val errRes = if (pwKind == PasswordErrorKind.WRONG) {
                                            R.string.browser_wrong_password
                                        } else {
                                            R.string.browser_password_required
                                        }
                                        extractPasswordRetry = ExtractPasswordRetry(file, resolvedDest, effectiveNewFolder, deleteAfter, errRes)
                                    } else if (isResourceLimitError(err)) {
                                        extractLimitRetry = ExtractLimitRetry(
                                            file = file,
                                            dest = resolvedDest,
                                            password = chosenPassword,
                                            isNewFolder = effectiveNewFolder,
                                            deleteAfter = deleteAfter,
                                            reason = err?.message.orEmpty()
                                        )
                                    } else {
                                        reportExtraction(context, vm, scope, snackbar, r, deleteAfter)
                                    }
                                }
                            }
                        ) {
                            Text(stringResource(if (needsExistingAccess) R.string.low_space_zip_extract_normal else R.string.action_extract))
                        }
                    }
                }
            },
            dismissButton = {
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> {
                        TextButton(onClick = { mode = ExtractDialogMode.OPTIONS }) {
                            Text(stringResource(R.string.bridge_back))
                        }
                    }
                    ExtractDialogMode.VERIFY -> {
                        if (!isVerifyBusy) {
                            TextButton(onClick = {
                                vm.closeVerify()
                                onInlineVerifyChange(false)
                                mode = ExtractDialogMode.OPTIONS
                            }) { Text(stringResource(R.string.bridge_back)) }
                        }
                    }
                    ExtractDialogMode.LOW_SPACE_RUN -> {
                        if (isLowSpaceRunning) {
                            TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.low_space_zip_minimize))
                            }
                        } else if (lowSpaceResult is LowSpaceRunResult.Paused) {
                            TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_close))
                            }
                        }
                    }
                    ExtractDialogMode.OPTIONS -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = {
                                onPendingExtractChange(null)
                                vm.openPreview(file)
                            }) { Text(stringResource(R.string.browser_preview)) }
                            TextButton(onClick = {
                                onInlineVerifyChange(true)
                                mode = ExtractDialogMode.VERIFY
                                vm.verifyArchive(file)
                            }) { Text(stringResource(R.string.browser_verify)) }
                            TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    }
                }
            }
        )
    }

    extractPasswordRetry?.let { retry ->
        var retryPassword by remember(retry) { mutableStateOf("") }
        val isWrong = retry.errorRes == R.string.browser_wrong_password
        fun launchRetry() {
            val entered = retryPassword
            retryPassword = ""
            extractPasswordRetry = null
            vm.startExtractTo(context, retry.file, retry.dest, entered) { r, resolvedDest ->
                val effectiveNewFolder = retry.isNewFolder || resolvedDest.absolutePath != retry.dest.absolutePath
                val err = r.exceptionOrNull()
                val pwKind = classifyPasswordError(err)
                if (pwKind != PasswordErrorKind.NONE) {
                    val errRes = if (pwKind == PasswordErrorKind.WRONG) {
                        R.string.browser_wrong_password
                    } else {
                        R.string.browser_password_required
                    }
                    extractPasswordRetry = retry.copy(dest = resolvedDest, isNewFolder = effectiveNewFolder, errorRes = errRes)
                } else if (isResourceLimitError(err)) {
                    extractLimitRetry = ExtractLimitRetry(
                        file = retry.file,
                        dest = resolvedDest,
                        password = entered,
                        isNewFolder = effectiveNewFolder,
                        deleteAfter = retry.deleteAfter,
                        reason = err?.message.orEmpty()
                    )
                } else {
                    reportExtraction(context, vm, scope, snackbar, r, retry.deleteAfter)
                }
            }
        }
        AlertDialog(
            onDismissRequest = { extractPasswordRetry = null },
            icon = { Icon(AppSymbols.Lock, null) },
            title = { Text(retry.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(retry.errorRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isWrong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PasswordField(
                        value = retryPassword,
                        onValueChange = { retryPassword = it },
                        label = stringResource(R.string.word_password),
                        isError = isWrong,
                        onDone = { if (retryPassword.isNotEmpty()) launchRetry() }
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = retryPassword.isNotEmpty(),
                    onClick = ::launchRetry
                ) { Text(stringResource(R.string.action_extract)) }
            },
            dismissButton = {
                TextButton(onClick = { extractPasswordRetry = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    extractLimitRetry?.let { retry ->
        AlertDialog(
            onDismissRequest = { extractLimitRetry = null },
            icon = { Icon(AppSymbols.Warning, null) },
            title = { Text(stringResource(R.string.browser_extract_limit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.browser_extract_limit_message),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (retry.reason.isNotBlank()) {
                        Text(
                            text = retry.reason,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = stringResource(R.string.browser_extract_limit_protections_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val req = retry
                    extractLimitRetry = null
                    vm.startExtractTo(context, req.file, req.dest, req.password, relaxLimits = true) { r, _ ->
                        reportExtraction(context, vm, scope, snackbar, r, req.deleteAfter)
                    }
                }) { Text(stringResource(R.string.browser_extract_limit_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { extractLimitRetry = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showFolderPicker) {
        FolderPickerDialog(
            startDir = extractCustomDir ?: pendingExtract?.let { safeExtractBaseDirFast(context, it, currentDir) } ?: currentDir,
            vm = vm,
            onPick = {
                extractCustomDir = it
                extractDest = ExtractDest.CUSTOM
                showFolderPicker = false
            },
            onDismiss = { showFolderPicker = false }
        )
    }
}

@Composable
private fun SpaceMetricRow(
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
private fun EngineSpaceCheckContent(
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
private fun UnifiedSpaceAndLowSpaceCard(
    canCheckSpace: Boolean,
    showLowSpaceToggle: Boolean,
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
                        .padding(horizontal = 14.dp, vertical = 12.dp),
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
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(
                                if (showLowSpaceToggle) R.string.low_space_zip_space_card_title
                                else R.string.bridge_check_space
                            ),
                            style = MaterialTheme.typography.labelLarge
                        )
                        val summary = when {
                            plan == null -> stringResource(R.string.low_space_zip_space_card_checking)
                            plan.eligible -> stringResource(
                                R.string.low_space_zip_space_card_summary,
                                formatBytes(plan.normalRequiredBytes),
                                formatBytes(plan.lowSpaceRequiredBytes),
                                formatBytes(plan.availableBytes)
                            )
                            showLowSpaceToggle -> stringResource(R.string.low_space_zip_space_card_default)
                            else -> stringResource(lowSpaceFailureRes(plan.failure))
                        }
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        AppSymbols.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (canCheckSpace && showLowSpaceToggle) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
            }
            if (showLowSpaceToggle) {
                val eligible = plan?.eligible == true
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = eligible) { onToggleLowSpace(!lowSpaceEnabled) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.low_space_zip_toggle_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (eligible || plan == null) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = stringResource(R.string.low_space_zip_beta_badge),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .background(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(6.dp)
                                    )
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                        val detail = when {
                            plan == null -> stringResource(R.string.low_space_zip_space_card_checking)
                            plan.eligible -> stringResource(R.string.low_space_zip_toggle_subtitle)
                            else -> stringResource(lowSpaceFailureRes(plan.failure))
                        }
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (plan != null && plan.eligible &&
                            plan.copyFallbackRequiredBytes > plan.lowSpaceRequiredBytes
                        ) {
                            Text(
                                stringResource(
                                    R.string.low_space_zip_copy_fallback_cost,
                                    formatBytes(plan.copyFallbackRequiredBytes)
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = lowSpaceEnabled && eligible,
                        onCheckedChange = { onToggleLowSpace(it) },
                        enabled = eligible
                    )
                }
                if (hasPendingJob) {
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

private data class ExtractRecovery(
    val selected: File,
    val selectedCanonical: String?,
    val status: LowSpacePendingStatus,
    val saved: List<QuarantinedLowSpaceJob>
)

private enum class LowSpaceRoute { DIRECT, PRIVILEGED_SOURCE, NONE }

private data class ExtractStorageAccess(
    val archive: File,
    val destination: File,
    val elevationMode: String,
    val route: LowSpaceRoute
)

private data class RoutedLowSpacePlan(val access: ExtractStorageAccess, val plan: LowSpacePlan)

private fun File.canonicalPathOrNull(): String? = runCatching { canonicalPath }.getOrNull()

/** Only the selected source may be elevated. All publication still uses direct app access. */
private fun classifyExtractStorage(
    archive: File,
    destination: File,
    volumes: List<AppVolume>,
    providerVolumes: Set<String>,
    elevationMode: String
): ExtractStorageAccess {
    fun protected(path: String): Boolean =
        isAndroidDataOrObbPath(path) || isAndroidSystemPath(path)

    fun providerOnly(path: String): Boolean = volumes.any { volume ->
        if (volume.id !in providerVolumes) return@any false
        val root = volume.root.canonicalPathOrNull()?.let(::File)?.toPath() ?: return@any false
        File(path).toPath().startsWith(root)
    }

    val source = archive.canonicalPathOrNull()
    val target = destination.canonicalPathOrNull()
    val closest = if (target == null) null else {
        generateSequence(File(target)) { it.parentFile }.firstOrNull { it.exists() }
    }
    val directOutput = target != null && !protected(destination.absolutePath) && !protected(target) &&
        !providerOnly(target) && closest?.isDirectory == true && closest.canWrite()
    val route = when {
        !directOutput || source == null || providerOnly(source) -> LowSpaceRoute.NONE
        !protected(archive.absolutePath) && !protected(source) && archive.canRead() && archive.canWrite() ->
            LowSpaceRoute.DIRECT
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            (elevationMode == "shizuku" || elevationMode == "root") &&
            archive.absolutePath == source && isAndroidDataOrObbPath(source) &&
            canUseElevatedForPath(source, write = true) ->
            LowSpaceRoute.PRIVILEGED_SOURCE
        else -> LowSpaceRoute.NONE
    }
    return ExtractStorageAccess(archive, destination, elevationMode, route)
}

private fun createBrowserLowSpaceEngine(journalDir: File, source: LowSpaceArchiveAccess? = null): LowSpaceZipEngine =
    LowSpaceZipEngine(
        journalDir,
        renameNoReplace = { from, to ->
            if (!RustBridge.isLoaded()) 2 else try {
                RustBridge.lowspaceRenameNoReplace(from.absolutePath, to.absolutePath)
            } catch (_: UnsatisfiedLinkError) {
                2
            }
        },
        archiveAccess = source
    )

private fun savedLowSpaceActor(identity: String): String? = when {
    identity.startsWith("shizuku:2000:") -> "shizuku:2000"
    identity.startsWith("shizuku:0:") -> "shizuku:0"
    else -> null
}

private fun recoveryUnavailable() = LowSpaceRecoveryResult.Refused(
    LowSpaceFailure.IO_ERROR, "Recorded or authorized archive access is unavailable"
)

private suspend fun <T : Any> withBrowserLowSpaceEngine(
    route: ExtractStorageAccess,
    journalDir: File,
    writable: Boolean,
    expectedIdentity: String? = null,
    action: (LowSpaceZipEngine, File, String?) -> T
): T? {
    val savedActor = expectedIdentity?.let(::savedLowSpaceActor)
    if (route.route == LowSpaceRoute.DIRECT) {
        if (savedActor != null) return null
        return action(createBrowserLowSpaceEngine(journalDir), route.archive, null)
    }
    if (route.route != LowSpaceRoute.PRIVILEGED_SOURCE ||
        (expectedIdentity != null && savedActor == null)
    ) return null
    val requiredActor = when (route.elevationMode) {
        "root" -> {
            if (savedActor != null && savedActor != "shizuku:0") return null
            "shizuku:0"
        }
        "shizuku" -> savedActor
        else -> return null
    }
    val canonicalSource = route.archive.canonicalPathOrNull()?.let(::File) ?: return null
    if (route.archive.absolutePath != canonicalSource.absolutePath) return null
    val source = ShizukuEngine.openLowSpaceSource(canonicalSource, writable, requiredActor) ?: return null
    // The adapter owns the client descriptor for this single operation; the engine only borrows it.
    val access = try {
        AndroidLowSpaceArchiveAccess(
            source.archive, source.descriptor, source.actorId, source.device,
            source.inode, source.writable, source::verifyNamedSource
        )
    } catch (e: Exception) {
        runCatching { source.descriptor.close() }
        return null
    }
    return access.use {
        if (expectedIdentity != null && access.identity != expectedIdentity) return null
        action(createBrowserLowSpaceEngine(journalDir, access), access.archive, access.identity)
    }
}

@Composable
private fun LowSpaceRunContent(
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

private fun lowSpaceFailureRes(failure: LowSpaceFailure?): Int = when (failure) {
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
    LowSpaceFailure.DIFFERENT_VOLUME -> R.string.low_space_zip_err_different_volume
    LowSpaceFailure.NOT_ZIP, LowSpaceFailure.BAD_FORMAT -> R.string.low_space_zip_err_not_zip
    else -> R.string.low_space_zip_err_io
}

private fun reportExtraction(
    context: Context,
    vm: BrowserViewModel,
    scope: CoroutineScope,
    snackbar: SnackbarHostState,
    result: Result<Unit>,
    deleteAfter: ArchiveDeletionPlan?
) {
    scope.launch {
        if (result.isSuccess && deleteAfter != null) {
            val unchanged = withContext(Dispatchers.IO) { deleteAfter.unchangedFiles() }
            if (unchanged.isEmpty()) {
                snackbar.showSnackbar(context.getString(R.string.archive_extracted_original_kept))
            } else {
                vm.deleteFiles(unchanged) { deleted ->
                    scope.launch {
                        val message = if (deleted.isSuccess) R.string.browser_extracted
                        else R.string.archive_extracted_cleanup_failed
                        snackbar.showSnackbar(context.getString(message))
                    }
                }
            }
        } else {
            val message = vm.archiveOpMessage(
                result.exceptionOrNull(), R.string.browser_extracted, R.string.browser_extraction_failed
            )
            snackbar.showSnackbar(context.getString(message))
        }
    }
}

internal fun isResourceLimitError(e: Throwable?): Boolean {
    val msg = e?.message ?: return false
    return msg.contains("limit exceeded:", ignoreCase = true) ||
        msg.contains("compression ratio", ignoreCase = true) ||
        msg.contains("exceeds limit", ignoreCase = true) ||
        msg.contains("entry limit", ignoreCase = true) ||
        msg.contains("total size", ignoreCase = true)
}
