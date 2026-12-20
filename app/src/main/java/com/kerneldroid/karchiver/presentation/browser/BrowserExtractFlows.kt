package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.Build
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessOutcome
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessRunner
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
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
    inspectSpace: suspend (SpaceCheckRequest) -> SpaceCheckResult = ::inspectLocalArchive
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val lowSpaceEnabled by remember(context) {
        SettingsRepository(context.applicationContext).settings.map { it.lowSpaceZipEnabled }
    }.collectAsStateWithLifecycle(initialValue = false)
    val lowSpaceEngine = remember(context) {
        LowSpaceZipEngine(context.applicationContext.noBackupFilesDir)
    }

    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by remember(pendingExtract?.absolutePath) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by remember(pendingExtract?.absolutePath) { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var useLowSpaceMode by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var deleteEmptyZip by remember(pendingExtract?.absolutePath) { mutableStateOf(true) }
    var showFolderPicker by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }

    pendingExtract?.let { file ->
        var mode by remember(file.absolutePath) { mutableStateOf(ExtractDialogMode.OPTIONS) }
        var password by remember(file.absolutePath) { mutableStateOf("") }
        var verifyPassword by remember(file.absolutePath, verify.passwordUsed) { mutableStateOf("") }
        var lowSpaceProgress by remember(file.absolutePath) { mutableStateOf<LowSpaceProgress?>(null) }
        var lowSpaceResult by remember(file.absolutePath) { mutableStateOf<LowSpaceRunResult?>(null) }
        var lowSpaceTaskId by remember(file.absolutePath) { mutableStateOf<Long?>(null) }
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
        val newFolder = remember(extractBaseDir.absolutePath, file.name) {
            File(extractBaseDir, safeExtractionFolderName(file.name))
        }
        val checkDestination = when (extractDest) {
            ExtractDest.HERE -> extractBaseDir
            ExtractDest.NEW_FOLDER -> newFolder
            ExtractDest.CUSTOM -> extractCustomDir
        }
        val isZip = file.name.endsWith(".zip", ignoreCase = true)
        val canCheck = BuildConfig.BRIDGE_SPACE_CHECK && spaceCheckEnabled && Build.VERSION.SDK_INT >= 27 &&
            isZip && password.isEmpty() && !extractDeleteAfter
        val showLowSpaceOption = lowSpaceEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            isZip && password.isEmpty()

        val lowSpacePlan by produceState<LowSpacePlan?>(
            initialValue = null,
            file.absolutePath,
            checkDestination?.absolutePath,
            isZip,
            showLowSpaceOption
        ) {
            val dest = checkDestination
            if (!isZip || dest == null || !showLowSpaceOption) {
                value = null
                return@produceState
            }
            value = withContext(Dispatchers.IO) {
                lowSpaceEngine.inspect(file, dest)
            }
        }

        val pendingJob by produceState(
            initialValue = null as com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob?,
            file.absolutePath,
            showLowSpaceOption
        ) {
            value = if (showLowSpaceOption) {
                withContext(Dispatchers.IO) { lowSpaceEngine.loadPendingJob() }
            } else null
        }

        fun launchLowSpace(dest: File, resumeOnly: Boolean = false) {
            if (lowSpaceTaskId != null) return
            val shouldDeleteEmpty = deleteEmptyZip
            val initial = LowSpaceProgress(
                phase = if (resumeOnly) LowSpacePhase.RECOVERING else LowSpacePhase.SCANNING
            )
            val process = LowSpaceProcessRunner.start(
                title = "${context.getString(R.string.low_space_zip_toggle_title)}: ${file.name}",
                destination = dest.absolutePath,
                initial = initial,
                genericError = context.getString(R.string.low_space_zip_phase_failed),
                cleanup = {},
            ) { onProgress, shouldPause ->
                val res = if (shouldPause()) {
                    LowSpaceRunResult.Paused(0, 0, 0L)
                } else if (resumeOnly) {
                    lowSpaceEngine.resumePendingJob(
                        onProgress = onProgress,
                        isCancelled = shouldPause
                    )
                } else {
                    lowSpaceEngine.run(
                        archive = file,
                        destDir = dest,
                        deleteEmptyZip = shouldDeleteEmpty,
                        onProgress = onProgress,
                        isCancelled = shouldPause
                    )
                }
                LowSpaceProcessOutcome(res)
            }
            lowSpaceTaskId = process.id
            lowSpaceResult = null
            lowSpaceProgress = initial
            mode = ExtractDialogMode.LOW_SPACE_RUN
            scope.launch {
                val watch = launch { process.progress.collect { lowSpaceProgress = it } }
                try {
                    val finished = process.outcome.await()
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
                            if (spaceRequest != null) {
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
                                        hasPendingJob = pendingJob != null && pendingJob?.archivePath == file.canonicalPath,
                                        pendingJobDone = pendingJob?.filesDone ?: 0,
                                        pendingJobTotal = pendingJob?.filesTotal ?: 0,
                                        onResumePending = {
                                            checkDestination?.let { launchLowSpace(it, resumeOnly = true) }
                                        }
                                    )
                                }

                                if (useLowSpaceMode && showLowSpaceOption && lowSpacePlan?.eligible == true) {
                                    Row(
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
                                    if (deletionPlan != null) {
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
                                checkDestination?.let { launchLowSpace(it, resumeOnly = false) }
                            }) { Text(stringResource(R.string.low_space_zip_resume)) }
                            else -> TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_ok))
                            }
                        }
                    }
                    ExtractDialogMode.OPTIONS -> {
                        val destReady = extractDest != ExtractDest.CUSTOM || extractCustomDir != null
                        val lowReady = !useLowSpaceMode || !showLowSpaceOption || lowSpacePlan?.eligible == true
                        Button(
                            enabled = destReady && lowReady,
                            onClick = {
                                val dest = when (extractDest) {
                                    ExtractDest.HERE -> extractBaseDir
                                    ExtractDest.NEW_FOLDER -> newFolder
                                    ExtractDest.CUSTOM -> extractCustomDir
                                } ?: return@Button
                                if (useLowSpaceMode && showLowSpaceOption && lowSpacePlan?.eligible == true) {
                                    launchLowSpace(dest, resumeOnly = false)
                                    return@Button
                                }
                                val chosenPassword = password
                                val isNewFolder = extractDest == ExtractDest.NEW_FOLDER
                                val deleteAfter = deletionPlan?.takeIf { extractDeleteAfter }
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
                        ) { Text(stringResource(R.string.action_extract)) }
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
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
                            showLowSpaceToggle && plan == null -> stringResource(R.string.low_space_zip_space_card_checking)
                            showLowSpaceToggle && plan != null && plan.eligible -> stringResource(
                                R.string.low_space_zip_space_card_summary,
                                formatBytes(plan.normalRequiredBytes),
                                formatBytes(plan.lowSpaceRequiredBytes),
                                formatBytes(plan.availableBytes)
                            )
                            else -> stringResource(R.string.low_space_zip_space_card_default)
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
    LowSpaceFailure.JOURNAL_CORRUPT -> R.string.low_space_zip_err_journal
    LowSpaceFailure.NOT_ZIP -> R.string.low_space_zip_err_not_zip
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
