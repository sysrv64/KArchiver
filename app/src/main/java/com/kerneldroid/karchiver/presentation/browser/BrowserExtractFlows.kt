@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import com.kerneldroid.karchiver.data.lowspace.SafLowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.storage.SafGrants
import android.os.Build
import android.os.Environment
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import com.kerneldroid.karchiver.presentation.components.dialogSizeSpring
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.lowSpaceSourceComponents
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.lowspace.AndroidLowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.LowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.LowSpaceDiscardResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessOutcome
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFormatDetector
import com.kerneldroid.karchiver.data.archive.ArchiveService
import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProcessRunner
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRecoveryResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.MoltCommittedMediaCollector
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.lowspace.MoltSplitArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.MoltClassicZipAccess
import com.kerneldroid.karchiver.data.lowspace.MoltVolumeProfile
import com.kerneldroid.karchiver.data.lowspace.parseMoltVolumeIdentity
import com.kerneldroid.karchiver.data.lowspace.directMoltNamedIdentity
import com.kerneldroid.karchiver.data.lowspace.moltJobContainsArchive
import com.kerneldroid.karchiver.data.lowspace.MoltSfxSelection
import com.kerneldroid.karchiver.data.lowspace.probeMoltSfx
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.quarantineConfirmedMoltRecovery
import com.kerneldroid.karchiver.data.lowspace.recordedDirectSourceReadable
import com.kerneldroid.karchiver.data.space.DirectSpaceBudget
import com.kerneldroid.karchiver.data.space.LocalVolume
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.data.space.SpaceStamp
import com.kerneldroid.karchiver.data.space.inspectLocalArchive
import com.kerneldroid.karchiver.data.space.probeDirectSpaceBudget
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal enum class ExtractDest { HERE, NEW_FOLDER, CUSTOM }
private enum class ExtractDialogMode { OPTIONS, SPACE_CHECK, LOW_SPACE_RUN, VERIFY }

private val ExtractDialogModeSaver = Saver<ExtractDialogMode, Boolean>(
    save = { it == ExtractDialogMode.SPACE_CHECK },
    restore = { if (it) ExtractDialogMode.SPACE_CHECK else ExtractDialogMode.OPTIONS }
)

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
    requestedRecovery: PendingLowSpaceJob? = null,
    requestedSavedRecovery: QuarantinedLowSpaceJob? = null,
    sfxSelection: MoltSfxSelection? = null,
    previewVisible: Boolean,
    onPendingExtractChange: (File?) -> Unit,
    onOpenRecordedRecovery: (PendingLowSpaceJob) -> Unit = {},
    verify: VerifyUiState = VerifyUiState(),
    onInlineVerifyChange: (Boolean) -> Unit = {},
    onExtractionSubmitted: (File) -> Unit = {},
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    spaceCheckEnabled: Boolean = BuildConfig.BRIDGE_SPACE_CHECK,
    inspectSpace: suspend (SpaceCheckRequest) -> SpaceCheckResult = defaultInspectSpace
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val settingsRepo = remember(context) { SettingsRepository(context.applicationContext) }
    val lowSpaceEnabled by remember(settingsRepo) {
        settingsRepo.settings.map { it.lowSpaceZipEnabled }
    }.collectAsStateWithLifecycle(initialValue = false)
    val lowSpaceJournalDir = remember(context) { context.applicationContext.moltPrivateJournalDirectory() }
    val lowSpaceEngine = remember(lowSpaceJournalDir) { createBrowserLowSpaceEngine(lowSpaceJournalDir) }
    val elevationMode by remember(vm) { vm.state.map { it.elevationMode } }
        .collectAsStateWithLifecycle(initialValue = "off")
    val grants = remember(context) { SafGrants(context.applicationContext) }
    val grantedTrees by vm.safGrants.collectAsStateWithLifecycle()
    val resolver = context.applicationContext.contentResolver
    val storageVolumes by vm.volumes.collectAsStateWithLifecycle()
    val forcedProviderVolumes by vm.forcedSaf.collectAsStateWithLifecycle()
    val safAutoFallback by vm.safAutoFallback.collectAsStateWithLifecycle()
    val activeTaskCount by vm.activeTaskCount.collectAsStateWithLifecycle()
    val elevationScopes by remember(settingsRepo) {
        settingsRepo.settings.map { it.elevatedScopes }
    }.collectAsStateWithLifecycle(initialValue = ElevatedPolicy.currentScopes())

    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by rememberSaveable(pendingExtract?.absolutePath) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by rememberSaveable(pendingExtract?.absolutePath) { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var useLowSpaceMode by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var showLowSpaceBetaAlert by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var deleteEmptyZip by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var showFolderPicker by rememberSaveable(pendingExtract?.absolutePath) { mutableStateOf(false) }

    pendingExtract?.let { file ->
        // Only a passive pane is restorable. A recreated Activity must never
        // resume an archive mutation or reuse a password from saved state.
        var mode by rememberSaveable(file.absolutePath, stateSaver = ExtractDialogModeSaver) {
            mutableStateOf(ExtractDialogMode.OPTIONS)
        }
        var password by remember(file.absolutePath) { mutableStateOf("") }
        var passwordRevision by remember(file.absolutePath) { mutableIntStateOf(0) }
        var verifyPassword by remember(file.absolutePath, verify.attempt) { mutableStateOf("") }
        var lowSpaceProgress by remember(file.absolutePath) { mutableStateOf<LowSpaceProgress?>(null) }
        var lowSpaceResult by remember(file.absolutePath) { mutableStateOf<LowSpaceRunResult?>(null) }
        var lowSpaceTaskId by remember(file.absolutePath) { mutableStateOf<Long?>(null) }
        var activeLowSpaceDestination by remember(file.absolutePath) { mutableStateOf<File?>(null) }
        var activeSourceIdentity by remember(file.absolutePath) { mutableStateOf<String?>(null) }
        var activeSourceSplitBytes by remember(file.absolutePath) { mutableStateOf<Long?>(null) }
        var activeSourceLengths by remember(file.absolutePath) { mutableStateOf<List<Long>?>(null) }
        var pendingRefresh by remember(file.absolutePath) { mutableIntStateOf(0) }
        var quarantineSnapshot by remember(file.absolutePath) { mutableStateOf<LowSpacePendingStatus?>(null) }
        var chooseSavedRecovery by remember(file.absolutePath) { mutableStateOf(false) }
        var rollbackJob by remember(file.absolutePath) { mutableStateOf<PendingLowSpaceJob?>(null) }
        var journalUpdating by remember(file.absolutePath) { mutableStateOf(false) }
        val isLowSpaceRunning = mode == ExtractDialogMode.LOW_SPACE_RUN && lowSpaceResult == null
        val savedRecoveryLaunch = requestedSavedRecovery?.takeIf { it.job.archivePath == file.absolutePath }
        val recoveryLaunch = requestedRecovery?.takeIf { it.archivePath == file.absolutePath }
            ?: savedRecoveryLaunch?.job
        val recoveryOnly = recoveryLaunch != null
        val selectedSfx = sfxSelection?.takeIf { it.archive == file }
        val isSfx = selectedSfx != null
        val isSplitFirst = MoltSplitArchiveAccess.isFirst(file.name)
        val isSplitPart = MoltSplitArchiveAccess.isDottedPart(file.name)
        val isClassicDataPart = MoltClassicZipAccess.isDataPart(file.name)
        var splitConfirmation by remember(file.absolutePath) { mutableStateOf<SplitMoltConfirmation?>(null) }
        var explicitVolumePaths by remember(file.absolutePath) { mutableStateOf<List<File>?>(null) }
        var draftVolumeFolders by remember(file.absolutePath) { mutableStateOf<List<File>?>(null) }
        var pickingVolumeFolder by remember(file.absolutePath) { mutableStateOf(false) }
        val volumeFolderRequest = remember(file, draftVolumeFolders, storageVolumes, forcedProviderVolumes) { Any() }
        val volumeFolderPreview by produceState<VolumeFolderPreview?>(null, volumeFolderRequest) {
            val folders = draftVolumeFolders
            value = if (folders == null) null else withContext(Dispatchers.IO) {
                val scanContext = currentCoroutineContext()
                VolumeFolderPreview(volumeFolderRequest,
                    MoltVolumeFolderSelection.resolve(file, folders, isCancelled = { !scanContext.isActive }) { candidate ->
                        directMoltPathAllowed(candidate, storageVolumes, forcedProviderVolumes)
                    })
            }
        }
        val currentVolumePreview = volumeFolderPreview?.takeIf { it.request === volumeFolderRequest }
        var reviewedRecoveryLaunch by remember(file.absolutePath, recoveryLaunch?.journalGeneration, savedRecoveryLaunch?.id) {
            mutableStateOf(false)
        }

        LaunchedEffect(mode) {
            onInlineVerifyChange(mode == ExtractDialogMode.VERIFY)
        }

        val deletionSnapshot by produceState<CheckedArchiveDeletion?>(null, file.absolutePath) {
            value = withContext(Dispatchers.IO) {
                CheckedArchiveDeletion(file, if (isInsideCacheDir(context, file)) null else ArchiveDeletionPlan.capture(file))
            }
        }
        val checkedDeletion = deletionSnapshot?.takeIf { it.selected == file }
        val deletionPlan = checkedDeletion?.plan?.takeIf { it.selected == file }
        val baseRequest = remember(file.absolutePath, currentDir.absolutePath) { Any() }
        val resolvedBase by produceState<Pair<Any, File>?>(null, baseRequest) {
            value = baseRequest to withContext(Dispatchers.IO) { safeExtractBaseDir(context, file, currentDir) }
        }
        val currentBase = resolvedBase?.takeIf { it.first === baseRequest }?.second
        val extractBaseDir = currentBase ?: safeExtractBaseDirFast(context, file, currentDir)
        val newFolder = remember(extractBaseDir.absolutePath, file, elevationMode) {
            // Give protected sources a useful direct output on their emulated storage volume.
            // "Here" still means the source folder; it uses normal extraction if privileged.
            val parent = if (elevationMode in setOf("shizuku", "nightzuku", "root") &&
                isAndroidDataOrObbPath(file.absolutePath)
            ) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) else extractBaseDir
            File(parent, safeExtractionFolderName(file.name))
        }
        val checkDestination = recoveryLaunch?.destDir?.let(::File) ?: when (extractDest) {
            ExtractDest.HERE -> extractBaseDir
            ExtractDest.NEW_FOLDER -> newFolder
            ExtractDest.CUSTOM -> extractCustomDir
        }
        // Some later numbered volumes still have a recognized archive suffix
        // (for example part02.rar). They are never fresh Molt anchors.
        val isLowSpaceArchive = (!isSplitPart || isSplitFirst) &&
            (LowSpaceFormatDetector.supportsName(file.name) || isSfx || isSplitFirst)
        // The same path can be reclassified after a grant, volume or forced-SAF
        // preference changes. A unique request token distinguishes that scan even
        // when its result has the same data-class fields (or A -> B -> A navigation).
        val routeRequest = remember(file, checkDestination, currentBase != null, storageVolumes, forcedProviderVolumes, elevationMode, grantedTrees, recoveryLaunch, selectedSfx, explicitVolumePaths) {
            Any()
        }
        val routedStorageAccess by produceState<RoutedStorageAccess?>(null, routeRequest) {
            val dest = checkDestination
            value = if (dest == null || currentBase == null) null else withContext(Dispatchers.IO) {
                val classified = try {
                    classifyExtractStorage(
                        grants, file, dest, storageVolumes, forcedProviderVolumes, elevationMode,
                        expectedIdentity = recoveryLaunch?.sourceIdentity ?: selectedSfx?.sourceIdentity,
                        cleanupJob = recoveryLaunch, explicitVolumePaths = explicitVolumePaths
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                RoutedStorageAccess(routeRequest, classified)
            }
        }
        val currentRoute = routedStorageAccess?.takeIf { it.request === routeRequest }
        val access = currentRoute?.access
        val routeCheckFailed = currentRoute != null && access == null
        // Keep old geometry while resolving the exact current request, without
        // allowing the old result to authorize a source open.
        val displayAccess = access ?: routedStorageAccess?.access?.takeIf {
            it.archive == file && it.elevationMode == elevationMode
        }
        val needsExistingAccess = routeCheckFailed || displayAccess?.route == LowSpaceRoute.NONE
        val descriptorSource = displayAccess?.route == LowSpaceRoute.PRIVILEGED_SOURCE || displayAccess?.route == LowSpaceRoute.SAF_SOURCE
        val canCheck = !recoveryOnly && !isSfx && BuildConfig.BRIDGE_SPACE_CHECK && spaceCheckEnabled && Build.VERSION.SDK_INT >= 27 &&
            (isLowSpaceArchive || FormatRegistry.isArchiveFile(file.name))
        val recoverySupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (isLowSpaceArchive || isSplitPart || isClassicDataPart || recoveryOnly)
        val showLowSpaceOption = !recoveryOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            isLowSpaceArchive && displayAccess?.route?.let { it != LowSpaceRoute.NONE } == true
        // The visible geometry may be reserved or held from a previous classification,
        // whereas enabled actions must always use the exact current access and plan.
        val optionSlots = extractOptionSlots(
            supportsMolt = !recoveryOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isLowSpaceArchive,
            hasDestination = checkDestination != null,
            route = when (displayAccess?.route) {
                null -> if (routeCheckFailed) ExtractDisplayRoute.UNAVAILABLE else ExtractDisplayRoute.PENDING
                LowSpaceRoute.DIRECT -> ExtractDisplayRoute.DIRECT
                LowSpaceRoute.PRIVILEGED_SOURCE, LowSpaceRoute.SAF_SOURCE -> ExtractDisplayRoute.DESCRIPTOR
                LowSpaceRoute.NONE -> ExtractDisplayRoute.UNAVAILABLE
            },
            routeIsCurrent = access != null,
            deletionChecked = checkedDeletion != null,
            hasDeletionPlan = deletionPlan != null
        )
        var spaceRefreshTick by remember(file.absolutePath, checkDestination?.absolutePath) { mutableIntStateOf(0) }
        var injectedSpaceRefreshEnabled by remember(file.absolutePath, checkDestination?.absolutePath) { mutableStateOf(false) }
        LaunchedEffect(needsExistingAccess, descriptorSource, isSfx, isSplitPart) {
            if (needsExistingAccess) useLowSpaceMode = false
            if (needsExistingAccess || descriptorSource || isSfx) extractDeleteAfter = false
            if (descriptorSource || isSfx || isSplitPart) deleteEmptyZip = false
        }

        val showSpaceCheck = mode == ExtractDialogMode.SPACE_CHECK && canCheck && checkDestination != null
        var requestedMoltBudget by remember(file.absolutePath) { mutableStateOf(mode == ExtractDialogMode.SPACE_CHECK) }
        val checkMoltSpace = requestedMoltBudget &&
            (mode == ExtractDialogMode.OPTIONS || mode == ExtractDialogMode.SPACE_CHECK) &&
            canCheck && inspectSpace === defaultInspectSpace
        RefreshSpaceOnForeground(
            active = showSpaceCheck,
            onRefresh = { spaceRefreshTick++ }
        )
        val inspectionRequest = remember(
            routeRequest, access, isLowSpaceArchive, canCheck, showLowSpaceOption, spaceRefreshTick, passwordRevision,
            isLowSpaceRunning, activeTaskCount, elevationScopes, checkMoltSpace
        ) { Any() }
        val inspectedLowSpacePlan by produceState<RoutedLowSpacePlan?>(null, inspectionRequest) {
            val dest = checkDestination
            val classified = access
            if (isLowSpaceRunning || activeTaskCount > 0 || !isLowSpaceArchive || dest == null || classified == null ||
                (!canCheck && !showLowSpaceOption)
            ) {
                value = null
                return@produceState
            }
            // Hidden 7z headers require the password for layout/calculation.
            // Debounce edits and keep each result tied to the exact request token.
            if (passwordRevision != 0) delay(350L)
            val entered = password.toCharArray()
            try {
                value = withContext(Dispatchers.IO) {
                    browserSpaceScanPermit.withPermit {
                        val inspectionContext = currentCoroutineContext()
                        var inspectedIdentity: String? = null
                        var classicCandidate = false
                        var inspectedGroupBytes: Long? = null
                        var inspectedGroupLengths: List<Long>? = null
                        val beforeBudget = if (checkMoltSpace) probeDirectSpaceBudget(dest, requireEmpty = false, bindContents = true) else null
                        var checkerSourceCurrent: (() -> Boolean)? = null
                        var checkerDescriptor: MoltDescriptorSpaceEvidence? = null
                        // Classification already ran for this exact request. The actual
                        // descriptor open still verifies live grant, path and actor.
                        val plan = withBrowserLowSpaceEngine(
                            resolver, classified, lowSpaceJournalDir, writable = false,
                            expectedIdentity = selectedSfx?.sourceIdentity,
                            onSplitLengths = { inspectedGroupLengths = it },
                            onClassicCandidate = { classicCandidate = true },
                            onDescriptorSpaceEvidence = if (beforeBudget == null) null else ({ observed -> checkerDescriptor = observed })
                        ) { engine, source, identity ->
                            inspectedIdentity = identity
                            if (beforeBudget != null && classified.route == LowSpaceRoute.DIRECT && identity != null) {
                                checkerSourceCurrent = directMoltSpaceLease(source.canonicalFile, identity)
                            }
                            val plan = engine.inspect(
                                source, dest, availableBytesOverride = beforeBudget?.availableBytes,
                                isCancelled = { !inspectionContext.isActive }, password = entered
                            )
                                .copy(archive = file)
                            val vector = identity?.let(::parseMoltVolumeIdentity)
                            if (vector != null && plan.eligible) {
                                val lengths = runCatching { vector.namedPhysicalLengths(source.canonicalFile) }.getOrNull()
                                val physical = runCatching {
                                    lengths?.fold(0L) { sum, length -> Math.addExact(sum, length) }
                                }.getOrNull()
                                if (lengths != inspectedGroupLengths || physical == null ||
                                    physical != vector.physicalSizeForLogicalArchive(plan.archiveSizeBytes)
                                ) {
                                    plan.copy(eligible = false, failure = LowSpaceFailure.SOURCE_CHANGED)
                                } else {
                                    inspectedGroupBytes = physical
                                    plan
                                }
                            } else plan
                        } ?: LowSpacePlan(
                            archive = file, destDir = dest, eligible = false, failure = LowSpaceFailure.ACCESS_UNAVAILABLE
                        )
                        val checkedBudget = beforeBudget?.takeIf {
                            plan.eligible && if (classified.route == LowSpaceRoute.DIRECT) {
                                checkerSourceCurrent?.invoke() == true
                            } else checkerDescriptor != null
                        }?.let { before ->
                            probeDirectSpaceBudget(dest, requireEmpty = false, bindContents = true)?.takeIf {
                                it.identity == before.identity && it.allocationUnit == before.allocationUnit
                            }
                        }
                        RoutedLowSpacePlan(
                            inspectionRequest, classified, plan, inspectedIdentity,
                            inspectedGroupBytes, inspectedGroupLengths, checkedBudget, checkerSourceCurrent, checkerDescriptor,
                            classicCandidate = classicCandidate,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                value = RoutedLowSpacePlan(
                    inspectionRequest, classified,
                    LowSpacePlan(archive = file, destDir = dest, eligible = false,
                        failure = LowSpaceFailure.ACCESS_UNAVAILABLE),
                    null, null, null, null, null, null, classicCandidate = false
                )
            } finally {
                entered.fill('\u0000')
            }
        }

        val activeMoltInspection = inspectedLowSpacePlan?.takeIf {
            it.request === inspectionRequest && it.access == access
        }
        val lowSpacePlan = activeMoltInspection?.plan
        val displayLowSpacePlan = lowSpacePlan ?: inspectedLowSpacePlan?.takeIf {
            it.access.archive == file && it.access.destination == checkDestination
        }?.plan
        val displayRetainsMetadata = displayLowSpacePlan?.retainsArchiveMetadata == true
        val activeVolumeGroup = activeMoltInspection?.identity?.let(::parseMoltVolumeIdentity)
        val groupedMolt = activeVolumeGroup != null
        val offerVolumeFolders = !recoveryOnly && !isSfx && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            MoltVolumeFolderSelection.offerFolders(
                direct = access?.route == LowSpaceRoute.DIRECT,
                firstNumbered = isSplitFirst,
                classicCandidate = activeMoltInspection?.classicCandidate == true,
                selectedMap = explicitVolumePaths != null,
                moltSelected = useLowSpaceMode,
                unresolvedSet = activeMoltInspection != null && !groupedMolt,
                failure = lowSpacePlan?.failure,
            )
        LaunchedEffect(lowSpacePlan?.retainsArchiveMetadata, groupedMolt) {
            if (lowSpacePlan?.retainsArchiveMetadata == true || groupedMolt) deleteEmptyZip = false
        }
        val recoveryRevision = pendingRefresh
        val recovery by produceState<ExtractRecovery?>(null, file, recoverySupported, isLowSpaceRunning, recoveryRevision) {
            if (!recoverySupported || isLowSpaceRunning) {
                value = null
                return@produceState
            }
            do {
                val snapshot = withContext(Dispatchers.IO) {
                    val status = lowSpaceEngine.pendingJobStatus()
                    ExtractRecovery(
                        file,
                        file.canonicalPathOrNull(),
                        status,
                        if (status is LowSpacePendingStatus.Unreadable) lowSpaceEngine.pendingConflictStatus() else status,
                        if (status == LowSpacePendingStatus.None) lowSpaceEngine.listQuarantinedJobs(file) else emptyList(),
                        recoveryRevision,
                    )
                }
                value = snapshot
                if (snapshot.status != LowSpacePendingStatus.Busy) break
                delay(250L)
            } while (true)
        }
        // produceState retains its last value during the next read. A paused
        // cut may now have a journal even if the pre-run snapshot had none.
        val selectedRecovery = recovery?.takeIf {
            recoverySupported && !isLowSpaceRunning && it.selected == file && it.revision == recoveryRevision
        }
        val pendingStatus = selectedRecovery?.status
        val savedRecoveries = selectedRecovery?.saved.orEmpty()
        val pendingJob = (pendingStatus as? LowSpacePendingStatus.Pending)?.job
        val pendingForThis = pendingJob != null &&
            (pendingJob.archivePath == selectedRecovery.selectedCanonical ||
                (recoveryOnly && pendingJob.archivePath == file.absolutePath))
        val pendingForSelectedMember = pendingForThis || (pendingJob != null &&
            selectedRecovery.selectedCanonical?.let { moltJobContainsArchive(pendingJob, it) } == true)
        val conflictStatus = selectedRecovery?.conflictStatus
        val conflictJob = (conflictStatus as? LowSpacePendingStatus.Pending)?.job
        val conflictsWithSelectedMember = conflictJob != null &&
            selectedRecovery.selectedCanonical?.let { moltJobContainsArchive(conflictJob, it) } == true
        // Opening from Processes is navigation, not authorization. If that row
        // went stale, show the current state and require explicit fresh review
        // before touching a different generation. A successful action in this
        // dialog may legitimately replace its generation.
        val savedLaunchStillCurrent = savedRecoveryLaunch != null && pendingStatus == LowSpacePendingStatus.None &&
            savedRecoveryLaunch.job.journalGeneration != null && savedRecoveryLaunch in savedRecoveries
        val visibleSavedRecoveries = if (savedRecoveryLaunch != null && !reviewedRecoveryLaunch) {
            if (savedLaunchStillCurrent) listOfNotNull(savedRecoveryLaunch) else emptyList()
        } else savedRecoveries
        val staleRecoveryLaunch = recoveryOnly && !reviewedRecoveryLaunch &&
            pendingStatus != null && pendingStatus != LowSpacePendingStatus.Busy &&
            (if (savedRecoveryLaunch != null && pendingStatus == LowSpacePendingStatus.None)
                !savedLaunchStillCurrent
            else !pendingForThis || pendingJob.journalGeneration != recoveryLaunch.journalGeneration)
        val recoveryPanel = recoveryOnly || pendingForSelectedMember
        val canQuarantine = (pendingStatus is LowSpacePendingStatus.Pending ||
            pendingStatus is LowSpacePendingStatus.Unreadable) &&
            (pendingStatus is LowSpacePendingStatus.Unreadable || pendingJob?.partialOutput != true) &&
            (!recoveryOnly || (pendingForThis && !staleRecoveryLaunch)) &&
            (!pendingForSelectedMember || pendingForThis)
        val recoveryControls = moltRecoveryControls(
            recoverySupported, lowSpaceEnabled, pendingStatus, pendingForThis && !staleRecoveryLaunch,
            selectedPathKnown = selectedRecovery?.selectedCanonical != null,
            selectedMemberOfPending = pendingForSelectedMember || conflictsWithSelectedMember,
            conflictStatus = conflictStatus
        )
        // A pending record is independent of the normal Extract destination
        // currently selected by the browser. Probe the actual recorded actor,
        // canonical destination and complete source vector before enabling
        // Resume. Never parse encrypted members or request fresh permissions here.
        val resumeRouteRequest = remember(
            pendingJob, pendingForThis, staleRecoveryLaunch, storageVolumes,
            forcedProviderVolumes, elevationMode, grantedTrees, recoveryRevision
        ) { Any() }
        val resumeProbe by produceState<MoltResumeRouteProof?>(null, resumeRouteRequest) {
            val job = pendingJob
            if (job == null || !pendingForThis || !recoveryControls.canResume || staleRecoveryLaunch) {
                value = null
                return@produceState
            }
            value = withContext(Dispatchers.IO) {
                val identity = job.sourceIdentity
                val issue = try {
                    recordedMoltDestinationIssue(job) ?: if (identity == null) MoltRecoveryIssue.SOURCE_UNAVAILABLE else {
                        val resumedAccess = classifyExtractStorage(
                            grants, file, File(job.destDir), storageVolumes, forcedProviderVolumes,
                            elevationMode, expectedIdentity = identity, cleanupJob = job
                        )
                        val sourceAvailable = when (resumedAccess.route) {
                            LowSpaceRoute.NONE -> false
                            LowSpaceRoute.DIRECT -> isMissingMoltFinalCleanup(job, file) ||
                                recordedDirectSourceReadable(file, identity)
                            else -> withBrowserLowSpaceEngine(
                                resolver, resumedAccess, lowSpaceJournalDir, writable = false, expectedIdentity = identity
                            ) { _, _, observedIdentity -> observedIdentity == identity } == true
                        }
                        if (sourceAvailable) null else MoltRecoveryIssue.SOURCE_UNAVAILABLE
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    MoltRecoveryIssue.SOURCE_UNAVAILABLE
                }
                MoltResumeRouteProof(resumeRouteRequest, job, issue)
            }
        }
        val currentResumeProbe = resumeProbe?.takeIf { it.matches(resumeRouteRequest, pendingJob) }
        val canResumeHere = recoveryControls.canResume && currentResumeProbe?.available == true

        val enableOriginalDeletion = !isSfx && optionSlots.enableDelete && recoveryControls.canDeleteOriginal
        LaunchedEffect(recoveryControls.canDeleteOriginal) {
            if (!recoveryControls.canDeleteOriginal) extractDeleteAfter = false
        }

        quarantineSnapshot?.let { confirmed ->
            AlertDialog(
                onDismissRequest = { quarantineSnapshot = null },
                title = { Text(stringResource(R.string.low_space_zip_quarantine_title)) },
                text = { Text(stringResource(R.string.low_space_zip_quarantine_detail)) },
                confirmButton = {
                    TextButton(onClick = {
                        quarantineSnapshot = null
                        journalUpdating = true
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    quarantineConfirmedMoltRecovery(lowSpaceEngine, confirmed)
                                }
                                pendingRefresh++
                                if (result is LowSpaceDiscardResult.Refused) {
                                    snackbar.showSnackbar(resources.getString(lowSpaceFailureRes(result.failure)))
                                } else {
                                    reviewedRecoveryLaunch = true
                                }
                            } finally {
                                journalUpdating = false
                            }
                        }
                    }) { Text(stringResource(R.string.low_space_zip_discard)) }
                },
                dismissButton = {
                    TextButton(onClick = { quarantineSnapshot = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        rollbackJob?.let { job ->
            val dest = File(job.destDir)
            AlertDialog(
                onDismissRequest = { rollbackJob = null },
                title = { Text(stringResource(R.string.low_space_zip_rollback_title)) },
                text = { Text(stringResource(R.string.low_space_zip_rollback_detail)) },
                confirmButton = {
                    TextButton(
                        enabled = job.recoveryStage == MoltRecoveryStage.CUT_INTENT,
                        onClick = {
                        val entered = password.toCharArray()
                        rollbackJob = null
                        journalUpdating = true
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    CooperativeForeground.withMaintenance {
                                        // Confirm the same source/destination/progress snapshot the
                                        // user saw, rather than borrowing a newer journal on click.
                                        val currentJob = lowSpaceEngine.pendingJobStatus()
                                        if (currentJob == LowSpacePendingStatus.Busy) {
                                            return@withMaintenance LowSpaceRecoveryResult.Refused(
                                                LowSpaceFailure.ARCHIVE_SERVICE_BUSY, null
                                            )
                                        }
                                        val generation = job.journalGeneration
                                        if (generation == null || job.recoveryStage != MoltRecoveryStage.CUT_INTENT ||
                                            (currentJob as? LowSpacePendingStatus.Pending)?.job != job
                                        ) {
                                            return@withMaintenance LowSpaceRecoveryResult.Refused(
                                                LowSpaceFailure.SOURCE_CHANGED, null
                                            )
                                        }
                                        val current = classifyExtractStorage(
                                            grants, file, dest, vm.volumes.value, vm.forcedSaf.value,
                                            vm.state.value.elevationMode,
                                            expectedIdentity = job.sourceIdentity
                                        )
                                        if (current.elevationMode != elevationMode) {
                                            return@withMaintenance recoveryUnavailable()
                                        }
                                        withBrowserLowSpaceEngine(
                                            resolver, current, lowSpaceJournalDir, writable = true,
                                            expectedIdentity = job.sourceIdentity
                                        ) { engine, source, _ ->
                                            engine.rollbackPendingCut(source, dest, generation, password = entered)
                                        }
                                            ?: recoveryUnavailable()
                                    } ?: LowSpaceRecoveryResult.Refused(LowSpaceFailure.ARCHIVE_SERVICE_BUSY, null)
                                }
                                pendingRefresh++
                                val message = when (result) {
                                    LowSpaceRecoveryResult.RolledBack -> R.string.low_space_zip_rollback_done
                                    is LowSpaceRecoveryResult.Refused -> lowSpaceFailureRes(result.failure)
                                    is LowSpaceRecoveryResult.Activated -> R.string.low_space_zip_err_journal
                                }
                                if (result == LowSpaceRecoveryResult.RolledBack) {
                                    reviewedRecoveryLaunch = true
                                    vm.refresh()
                                }
                                snackbar.showSnackbar(resources.getString(message))
                            } finally {
                                entered.fill('\u0000')
                                journalUpdating = false
                            }
                        }
                    }) { Text(stringResource(R.string.low_space_zip_rollback_title)) }
                },
                dismissButton = {
                    TextButton(onClick = { rollbackJob = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }

        if (chooseSavedRecovery && visibleSavedRecoveries.isNotEmpty()) {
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
                        for (saved in visibleSavedRecoveries) {
                            TextButton(
                                onClick = {
                                    val entered = password.toCharArray()
                                    chooseSavedRecovery = false
                                    journalUpdating = true
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                CooperativeForeground.withMaintenance {
                                                    val dest = File(saved.job.destDir)
                                                    val generation = saved.job.journalGeneration ?: return@withMaintenance LowSpaceRecoveryResult.Refused(
                                                        LowSpaceFailure.SOURCE_CHANGED, null
                                                    )
                                                    val current = classifyExtractStorage(
                                                        grants, file, dest, vm.volumes.value, vm.forcedSaf.value,
                                                        vm.state.value.elevationMode, expectedIdentity = saved.job.sourceIdentity,
                                                        cleanupJob = saved.job
                                                    )
                                                    if (current.elevationMode != elevationMode) return@withMaintenance recoveryUnavailable()
                                                    fun activate(engine: LowSpaceZipEngine, source: File): LowSpaceRecoveryResult =
                                                        engine.activateQuarantinedJob(
                                                            saved.id, source, dest, password = entered,
                                                            expectedGeneration = generation
                                                        )
                                                    if (current.route == LowSpaceRoute.DIRECT &&
                                                        isMissingMoltFinalCleanup(saved.job, file)
                                                    ) {
                                                        activate(createBrowserLowSpaceEngine(
                                                            lowSpaceJournalDir, expectedDirectIdentity = saved.job.sourceIdentity
                                                        ), file)
                                                    } else withBrowserLowSpaceEngine(
                                                        resolver, current, lowSpaceJournalDir, writable = false,
                                                        expectedIdentity = saved.job.sourceIdentity
                                                    ) { engine, source, _ -> activate(engine, source) } ?: recoveryUnavailable()
                                                } ?: LowSpaceRecoveryResult.Refused(LowSpaceFailure.ARCHIVE_SERVICE_BUSY, null)
                                            }
                                            pendingRefresh++
                                            if (result is LowSpaceRecoveryResult.Activated) reviewedRecoveryLaunch = true
                                            val message = when (result) {
                                                is LowSpaceRecoveryResult.Activated -> R.string.low_space_zip_restore_saved_ready
                                                is LowSpaceRecoveryResult.Refused -> lowSpaceFailureRes(result.failure)
                                                LowSpaceRecoveryResult.RolledBack -> R.string.low_space_zip_err_journal
                                            }
                                            snackbar.showSnackbar(resources.getString(message))
                                        } finally {
                                            entered.fill('\u0000')
                                            journalUpdating = false
                                        }
                                    }
                                }
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        stringResource(
                                            if (saved.job.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER)
                                                R.string.low_space_zip_committed_stage
                                            else R.string.low_space_zip_active_stage
                                        ),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                    Text(
                                        saved.job.destDir,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        savedMoltStats(saved.job),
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

        fun launchLowSpace(
            dest: File, resumeOnly: Boolean = false, continuePaused: Boolean = false,
            confirmedSplitBytes: Long? = null, confirmedSplitLengths: List<Long>? = null
        ) {
            if (lowSpaceTaskId != null || journalUpdating ||
                (if (resumeOnly) !canResumeHere else recoveryOnly || !recoveryControls.canStartFresh)
            ) return
            if ((isSplitFirst || groupedMolt) && !resumeOnly && !continuePaused &&
                (confirmedSplitBytes == null || confirmedSplitLengths == null)
            ) return
            val recordedResumeJob = pendingJob.takeIf { resumeOnly }
            val resumeGeneration = if (resumeOnly) recordedResumeJob?.journalGeneration ?: return else null
            if (resumeOnly) reviewedRecoveryLaunch = true
            val resumeIdentity = when {
                resumeOnly -> recordedResumeJob?.sourceIdentity
                continuePaused -> activeSourceIdentity
                else -> activeMoltInspection?.identity
            }
            activeLowSpaceDestination = dest
            // Retain the inspected/journalled source identity even if pause is
            // requested before the worker opens its descriptor.
            activeSourceIdentity = resumeIdentity
            val chosenSplitBytes = when {
                resumeOnly -> null
                continuePaused -> activeSourceSplitBytes
                else -> confirmedSplitBytes
            }
            activeSourceSplitBytes = chosenSplitBytes
            val chosenSplitLengths = when {
                resumeOnly -> null
                continuePaused -> activeSourceLengths
                else -> confirmedSplitLengths?.toList()
            }
            activeSourceLengths = chosenSplitLengths
            val chosenPassword = password.toCharArray()
            val shouldDeleteEmpty = deleteEmptyZip && !isSfx && !isSplitPart && !groupedMolt &&
                lowSpacePlan?.retainsArchiveMetadata != true
            val chosenElevation = elevationMode
            val chosenExplicitVolumes = if (resumeOnly) null else explicitVolumePaths?.toList()
            val currentVolumes = vm.volumes
            val currentForcedProviders = vm.forcedSaf
            val currentBrowserState = vm.state
            val initial = LowSpaceProgress(
                phase = if (resumeOnly) LowSpacePhase.RECOVERING else LowSpacePhase.SCANNING
            )
            val appContext = context.applicationContext
            val process = LowSpaceProcessRunner.start(
                title = "${resources.getString(R.string.low_space_zip_toggle_title)}: ${file.name}",
                destination = dest.absolutePath,
                initial = initial,
                genericError = resources.getString(R.string.low_space_zip_phase_failed),
                cleanup = { chosenPassword.fill('\u0000') },
                attachForeground = { id -> ArchiveService.attachCooperativeTask(appContext, id) },
                formatFailure = { failure -> appContext.getString(lowSpaceFailureRes(failure)) },
            ) { onProgress, shouldPause ->
                var operationIdentity: String? = null
                val committedMedia = MoltCommittedMediaCollector(currentVolumes.value.map { it.root })
                val current = classifyExtractStorage(
                    grants, file, dest, currentVolumes.value, currentForcedProviders.value,
                    currentBrowserState.value.elevationMode, expectedIdentity = resumeIdentity,
                    cleanupJob = recordedResumeJob, explicitVolumePaths = chosenExplicitVolumes
                )
                val res = try {
                    if (shouldPause()) {
                        LowSpaceRunResult.Paused(0, 0, 0L)
                    } else if (current.elevationMode != chosenElevation ||
                        (!resumeOnly && current != access) ||
                        resumeIdentity == null
                    ) {
                        LowSpaceRunResult.Failed(LowSpaceFailure.ACCESS_UNAVAILABLE, "Storage actor changed")
                    } else if (current.route == LowSpaceRoute.DIRECT && recordedResumeJob != null &&
                        isMissingMoltFinalCleanup(recordedResumeJob, file)
                    ) {
                        // A durable cleanup marker can outlive the already-authorized
                        // empty-source unlink. The engine verifies the exact missing
                        // source, generation, volume and output proofs without opening it.
                        operationIdentity = resumeIdentity
                        createBrowserLowSpaceEngine(lowSpaceJournalDir, expectedDirectIdentity = resumeIdentity,
                            onCommittedOutputs = committedMedia::record)
                            .resumePendingJob(
                                onProgress = onProgress, isCancelled = shouldPause, password = chosenPassword,
                                expectedArchive = file, expectedDestination = dest, expectedGeneration = resumeGeneration
                            )
                    } else withBrowserLowSpaceEngine(
                        resolver, current, lowSpaceJournalDir, writable = true, expectedIdentity = resumeIdentity,
                        expectedSplitSize = chosenSplitBytes, expectedSplitLengths = chosenSplitLengths,
                        onCommittedOutputs = committedMedia::record
                    ) { engine, source, identity ->
                        operationIdentity = identity
                        if (resumeOnly) {
                            engine.resumePendingJob(
                                onProgress = onProgress,
                                isCancelled = shouldPause,
                                password = chosenPassword,
                                expectedArchive = source,
                                expectedDestination = dest,
                                expectedGeneration = resumeGeneration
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
                    } ?: LowSpaceRunResult.Failed(LowSpaceFailure.ACCESS_UNAVAILABLE, "Authorized storage actor is unavailable")
                } finally {
                    // Engine has returned/released its mutation lock. Index only
                    // still-identical committed public files, never a tree.
                    bestEffort { MediaScanHelper.scanPaths(appContext, committedMedia.pathsForScan()) }
                }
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
                    lowSpaceProgress = process.progress.value
                    if (finished.sourceIdentity != null) activeSourceIdentity = finished.sourceIdentity
                    if (finished.result !is LowSpaceRunResult.Paused && password.isNotEmpty()) {
                        password = ""
                        passwordRevision++
                    }
                    // Re-read the storage estimate against the actual remainder (or
                    // removed source) rather than authorize using the pre-cut plan.
                    spaceRefreshTick++
                    pendingRefresh++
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

        val spaceRequest = if (showSpaceCheck && inspectSpace !== defaultInspectSpace) {
            buildSpaceCheckRequest(
                archive = file,
                destination = checkDestination,
                volumes = storageVolumes,
                forcedSaf = forcedProviderVolumes,
                excludedRoots = listOfNotNull(vm.repository.tempDir, File(context.applicationInfo.dataDir)),
                elevationMode = elevationMode,
                activeTaskCount = activeTaskCount
            )
        } else null

        // The ordinary worker picks a different storage route from destructive
        // Molt. Calculate each independently and bind both to the selected folder.
        val ordinaryRequest = remember(
            showSpaceCheck, file, checkDestination, storageVolumes, forcedProviderVolumes,
            grantedTrees, safAutoFallback, elevationMode, elevationScopes, passwordRevision,
            activeTaskCount, explicitVolumePaths, recoveryPanel, spaceRefreshTick
        ) { Any() }
        val observedOrdinarySpace by produceState<RoutedOrdinarySpace?>(null, ordinaryRequest) {
            val dest = checkDestination
            if (!showSpaceCheck || inspectSpace !== defaultInspectSpace) return@produceState
            val cacheDirectory = vm.repository.tempDir
            observeBrowserOrdinarySpace(
                inspect = {
                    val entered = password.toCharArray()
                    try {
                        if (activeTaskCount > 0 || recoveryPanel || explicitVolumePaths != null ||
                            !FormatRegistry.isArchiveFile(file.name)
                        ) {
                            BrowserOrdinarySpaceResult.Unavailable
                        } else {
                            val forced = withContext(Dispatchers.IO) {
                                grants.volumeIdFor(file, storageVolumes)?.let(forcedProviderVolumes::contains) == true ||
                                    grants.volumeIdFor(dest, storageVolumes)?.let(forcedProviderVolumes::contains) == true
                            }
                            if (forced) BrowserOrdinarySpaceResult.Unavailable else inspectBrowserOrdinarySpace(
                                archive = file,
                                destination = dest,
                                context = context.applicationContext,
                                // Already captured from context.cacheDir by the browser; don't
                                // create a cache directory just because the user checked space.
                                stagingDirectory = cacheDirectory,
                                journalDirectory = lowSpaceJournalDir,
                                mode = elevationMode,
                                hasPossibleSafGrant = { path ->
                                    safAutoFallback && grants.volumeIdFor(path, storageVolumes)?.let(grantedTrees::containsKey) == true
                                },
                                routeIsCurrent = {
                                    vm.state.value.elevationMode == elevationMode &&
                                        ElevatedPolicy.currentScopes() == elevationScopes &&
                                        vm.activeTaskCount.value == 0 && vm.volumes.value == storageVolumes &&
                                        vm.forcedSaf.value == forcedProviderVolumes && vm.safGrants.value == grantedTrees &&
                                        vm.safAutoFallback.value == safAutoFallback && vm.repository.tempDir == cacheDirectory
                                },
                                password = entered
                            )
                        }
                    } finally {
                        entered.fill('\u0000')
                    }
                },
                publish = {
                    value = RoutedOrdinarySpace(ordinaryRequest, it)
                }
            )
        }
        val currentOrdinarySpace = observedOrdinarySpace?.takeIf { it.request === ordinaryRequest }?.result
        val observedMoltSpace by produceState<RoutedMoltSpace?>(null, showSpaceCheck, activeMoltInspection) {
            val inspected = activeMoltInspection
            val budget = inspected?.checkerBudget
            val dest = checkDestination
            if (!checkMoltSpace || !showSpaceCheck || inspected == null || budget == null) return@produceState
            observeSpaceCheck(
                inspect = {
                    val need = inspected.plan.lowSpaceRequiredBytes
                    SpaceCheckResult.Estimate(need, 0L, budget.availableBytes,
                        (need - budget.availableBytes).coerceAtLeast(0L)) {
                        withContext(Dispatchers.IO) {
                            if (vm.activeTaskCount.value != 0 || vm.state.value.elevationMode != elevationMode ||
                                ElevatedPolicy.currentScopes() != elevationScopes
                            ) return@withContext null
                            val sourceCurrent = if (inspected.access.route == LowSpaceRoute.DIRECT) {
                                inspected.checkerSourceCurrent?.invoke() == true
                            } else if (inspected.identity != null && inspected.checkerDescriptor != null) {
                                var refreshed: MoltDescriptorSpaceEvidence? = null
                                val sameActor = withBrowserLowSpaceEngine(
                                    resolver, inspected.access, lowSpaceJournalDir,
                                    writable = false, expectedIdentity = inspected.identity,
                                    onDescriptorSpaceEvidence = { refreshed = it }
                                ) { _, _, observed -> observed == inspected.identity } == true
                                sameActor && refreshed == inspected.checkerDescriptor
                            } else false
                            if (!sourceCurrent) return@withContext null
                            probeDirectSpaceBudget(dest, requireEmpty = false, bindContents = true)?.takeIf {
                                it.identity == budget.identity && it.allocationUnit == budget.allocationUnit
                            }?.availableBytes
                        }
                    }
                },
                publish = { value = RoutedMoltSpace(inspected.request, it) }
            )
        }
        val currentMoltSpace = observedMoltSpace?.takeIf { it.request === inspectionRequest }?.result
        val moltBudgetUnavailable = lowSpacePlan?.eligible == true && activeMoltInspection.checkerBudget == null
        // A non-cooperative descriptor/inspection must not leave the checker
        // spinning forever. The timer belongs to the display request: a late
        // result cannot re-authorize an operation or survive a refresh.
        val moltDisplayRequest = remember(inspectionRequest, showSpaceCheck) { Any() }
        val expiredDisplayRequest by produceState<Any?>(null, moltDisplayRequest) {
            if (showSpaceCheck) {
                delay(30_000L)
                value = moltDisplayRequest
            }
        }
        val moltInspectTimedOut = expiredDisplayRequest === moltDisplayRequest &&
            lowSpacePlan == null
        val moltExpired = currentMoltSpace is SpaceCheckResult.Unavailable || (moltInspectTimedOut && !routeCheckFailed)
        val moltQuote = when {
            routeCheckFailed && checkDestination != null -> LowSpacePlan(
                archive = file, destDir = checkDestination, eligible = false,
                failure = LowSpaceFailure.ACCESS_UNAVAILABLE
            )
            currentMoltSpace is SpaceCheckResult.Estimate -> lowSpacePlan?.copy(availableBytes = currentMoltSpace.available)
            currentMoltSpace is SpaceCheckResult.Unavailable -> null
            else -> lowSpacePlan?.takeUnless { it.eligible }
        }

        if (draftVolumeFolders != null) {
            val folders = checkNotNull(draftVolumeFolders)
            val scan = currentVolumePreview?.scan
            val paths = (scan as? MoltVolumeFolderSelection.Scan.Ready)?.paths
            AlertDialog(
                stableWidth = true,
                onDismissRequest = { draftVolumeFolders = null },
                title = { Text(stringResource(R.string.low_space_zip_volume_folders_title)) },
                text = {
                    DialogScrollColumn(spacing = 8.dp) {
                        Text(stringResource(R.string.low_space_zip_volume_folders_description))
                        folders.forEachIndexed { index, folder ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(folder.absolutePath, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                if (index > 0) TextButton(onClick = {
                                    draftVolumeFolders = folders.filterIndexed { i, _ -> i != index }
                                }) { Text(stringResource(R.string.action_remove)) }
                            }
                        }
                        TextButton(
                            enabled = folders.size < MoltVolumeFolderSelection.MAX_FOLDERS,
                            onClick = { pickingVolumeFolder = true }
                        ) { Text(stringResource(R.string.low_space_zip_volume_folders_add)) }
                        androidx.compose.foundation.layout.Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 24.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (scan == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            } else if (scan == MoltVolumeFolderSelection.Scan.Incomplete) {
                                Text(
                                    stringResource(R.string.low_space_zip_volume_folders_incomplete),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            } else if (paths == null) {
                                Text(
                                    stringResource(R.string.low_space_zip_volume_folders_invalid),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(stringResource(R.string.low_space_zip_volume_folders_count, paths.size))
                                    paths.forEach { part ->
                                        Text(part.absolutePath, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = paths != null,
                        onClick = {
                            val current = currentVolumePreview?.scan as? MoltVolumeFolderSelection.Scan.Ready ?: return@TextButton
                            explicitVolumePaths = current.paths.toList()
                            extractDeleteAfter = false
                            deleteEmptyZip = false
                            draftVolumeFolders = null
                        }
                    ) { Text(stringResource(R.string.low_space_zip_volume_folders_use)) }
                },
                dismissButton = {
                    TextButton(onClick = { draftVolumeFolders = null }) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }
        if (pickingVolumeFolder) {
            FolderPickerDialog(
                startDir = draftVolumeFolders?.lastOrNull() ?: file.parentFile ?: currentDir,
                vm = vm,
                onPick = { selected ->
                    draftVolumeFolders = draftVolumeFolders?.let { paths ->
                        (paths + selected).distinct().take(MoltVolumeFolderSelection.MAX_FOLDERS)
                    }
                    pickingVolumeFolder = false
                },
                onDismiss = { pickingVolumeFolder = false }
            )
        }

        splitConfirmation?.let { confirmation ->
            val stillCurrent = activeMoltInspection?.request === confirmation.inspectionToken &&
                activeMoltInspection.identity == confirmation.identity &&
                checkDestination == confirmation.destination && useLowSpaceMode &&
                recoveryControls.canStartFresh && !journalUpdating
            AlertDialog(
                onDismissRequest = { splitConfirmation = null },
                title = { Text(stringResource(R.string.low_space_zip_split_confirm_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            pluralStringResource(
                                R.plurals.low_space_zip_split_confirm_message, confirmation.volumeCount,
                                confirmation.volumeCount,
                                file.name,
                                formatBytes(confirmation.totalBytes)
                            )
                        )
                        Text(confirmation.destination.absolutePath, style = MaterialTheme.typography.bodySmall)
                        if (confirmation.paths.isNotEmpty()) {
                            Column(Modifier.heightIn(max = 156.dp).verticalScroll(rememberScrollState())) {
                                confirmation.paths.forEach { path ->
                                    Text(path, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (!stillCurrent) {
                            Text(
                                stringResource(R.string.low_space_zip_recovery_changed),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = stillCurrent,
                        onClick = {
                            splitConfirmation = null
                            launchLowSpace(confirmation.destination, confirmedSplitBytes = confirmation.totalBytes,
                                confirmedSplitLengths = confirmation.volumeLengths)
                        }
                    ) { Text(stringResource(R.string.action_extract)) }
                },
                dismissButton = {
                    TextButton(onClick = { splitConfirmation = null }) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }

        val isVerifyBusy = mode == ExtractDialogMode.VERIFY && verify.isLoading
        val verifyReport = verify.report
        val verifyError = verify.error
        val needsVerifyPassword = mode == ExtractDialogMode.VERIFY && !isVerifyBusy &&
            ((verifyReport?.passwordRequired == true) ||
                verifyError == R.string.browser_password_required || verifyError == R.string.browser_wrong_password)

        // The first options frame must not contain speculative Standard/Molt or
        // deletion rows. Wait for the cheap route/deletion/recovery classification;
        // never wait for an entire archive scan. Slow providers get a cancellable
        // loading view; a subsequent destination change keeps the form mounted.
        val readyToReveal = initialExtractOptionsReady(
            baseResolved = currentBase != null,
            hasDestination = checkDestination != null,
            // A completed refusal is also a resolved UI state; it disables
            // the affected controls but must not block read-only Preview.
            routeResolved = currentRoute != null,
            deletionChecked = checkedDeletion != null,
            recoverySupported = recoverySupported,
            recoveryChecked = selectedRecovery != null
        )
        var optionsRevealed by remember(file.absolutePath) { mutableStateOf(false) }
        LaunchedEffect(readyToReveal) { if (readyToReveal) optionsRevealed = true }
        val preparingOptions = mode == ExtractDialogMode.OPTIONS && !optionsRevealed && !readyToReveal
        var showSlowPreparation by remember(file.absolutePath) { mutableStateOf(false) }
        var preparationTimedOut by remember(file.absolutePath) { mutableStateOf(false) }
        LaunchedEffect(file.absolutePath) {
            delay(120L)
            showSlowPreparation = true
            delay(14_880L)
            preparationTimedOut = true
        }

        // Swap the old body out before measuring the new one. AnimatedContent
        // kept both panes alive and remeasured the outgoing pane when its
        // asynchronous results were invalidated. Fade pixels, not window size.
        val motionAllowed = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
        val paneAlpha = remember(file.absolutePath, mode, motionAllowed) { Animatable(if (motionAllowed) 0f else 1f) }
        LaunchedEffect(paneAlpha) {
            if (motionAllowed) paneAlpha.animateTo(1f, tween(150))
            else paneAlpha.snapTo(1f)
        }

        // Preview is a child of these options. Retain destination and other draft choices
        // without stacking a second dialog window above the preview.
        if (!previewVisible && (!preparingOptions || routeCheckFailed || showSlowPreparation)) AlertDialog(
            secureContent = true,
            stableWidth = true,
            modifier = Modifier.widthIn(max = 400.dp),
            onDismissRequest = dismiss@{
                if (vm.preview.value.file == file) return@dismiss
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> mode = ExtractDialogMode.OPTIONS
                    ExtractDialogMode.VERIFY -> {
                        if (!isVerifyBusy) {
                            vm.closeVerify()
                            onInlineVerifyChange(false)
                            mode = ExtractDialogMode.OPTIONS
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
                Box(Modifier.fillMaxWidth().alpha(paneAlpha.value)) {
                    val activeMode = mode
                    when (activeMode) {
                        ExtractDialogMode.SPACE_CHECK -> {
                            val dest = checkDestination
                            if (inspectSpace === defaultInspectSpace && dest != null) {
                                EngineSpaceCheckContent(
                                    destination = dest,
                                    ordinary = currentOrdinarySpace,
                                    plan = moltQuote,
                                    moltSupported = isLowSpaceArchive && !recoveryPanel,
                                    moltExpired = moltExpired,
                                    moltBudgetUnavailable = moltBudgetUnavailable,
                                    activeWork = activeTaskCount > 0,
                                    onRefresh = { spaceRefreshTick++ }
                                )
                            } else if (spaceRequest != null) {
                                SpaceCheckContent(
                                    request = spaceRequest,
                                    attempt = spaceRefreshTick,
                                    onRefreshEnabledChange = { injectedSpaceRefreshEnabled = it },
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
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                LowSpaceRunContent(
                                    progress = lowSpaceProgress,
                                    result = lowSpaceResult
                                )
                                if (lowSpaceResult is LowSpaceRunResult.Paused && pendingForThis &&
                                    recoveryControls.canResume && !canResumeHere
                                ) {
                                    MoltRecordedAccessNotice(pendingJob, currentResumeProbe, onRecheck = { pendingRefresh++ })
                                }
                            }
                        }

                        ExtractDialogMode.OPTIONS -> if (preparingOptions) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                val failed = preparationTimedOut || routeCheckFailed
                                Text(stringResource(if (failed)
                                    R.string.space_check_normal_unavailable else R.string.space_check_scanning))
                                if (!failed) LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        } else {
                            val pickFolder = rememberDialogChildAction(file.absolutePath to mode) {
                                if (mode == ExtractDialogMode.OPTIONS) {
                                    extractDest = ExtractDest.CUSTOM
                                    showFolderPicker = true
                                }
                            }
                            val openSpaceCheck = rememberDialogChildAction(file.absolutePath to mode) {
                                if (mode == ExtractDialogMode.OPTIONS) {
                                    requestedMoltBudget = true
                                    spaceRefreshTick++
                                    mode = ExtractDialogMode.SPACE_CHECK
                                }
                            }
                            // Keep the scrollable column free of animateContentSize so the dialog
                            // measures all options immediately on open instead of clamping vertically.
                            Column(
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (recoveryPanel) {
                                    Text(
                                        stringResource(R.string.low_space_zip_saved_recovery),
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    val shown = pendingJob?.takeIf { pendingForSelectedMember } ?: recoveryLaunch
                                    if (shown != null) {
                                        val group = shown.sourceIdentity?.let(::parseMoltVolumeIdentity)
                                        if (group != null) {
                                            Text(
                                                pluralStringResource(
                                                    R.plurals.low_space_zip_split_recovery, group.inodes.size,
                                                    group.inodes.size, File(shown.archivePath).name
                                                ),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                        if (pendingForSelectedMember && !pendingForThis) {
                                            TextButton(onClick = { onOpenRecordedRecovery(shown) }) {
                                                Text(stringResource(R.string.low_space_zip_open_recovery))
                                            }
                                        }
                                        Text(stringResource(R.string.browser_destination), style = MaterialTheme.typography.labelLarge)
                                        Text(shown.destDir, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            savedMoltStats(shown),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (shown.partialOutput) {
                                            Text(
                                                stringResource(R.string.low_space_zip_partial_recovery_notice),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                            shown.partialOutputPath?.let { stage ->
                                                Text(
                                                    stringResource(R.string.low_space_zip_partial_stage_path, stage),
                                                    style = MaterialTheme.typography.bodySmall
                                                )
                                            }
                                        }
                                        if (shown.bytesDoneExact) {
                                            Text(
                                                stringResource(R.string.low_space_zip_recovery_bytes, formatBytes(shown.bytesDone)),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            stringResource(
                                                when {
                                                    shown.finalCleanupAuthorized -> R.string.low_space_zip_cleanup_pending
                                                    shown.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER ->
                                                        R.string.low_space_zip_committed_continuation
                                                    else -> R.string.low_space_zip_active_cut
                                                }
                                            ),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                } else {
                                    if (isSfx) {
                                        Text(
                                            stringResource(R.string.low_space_zip_sfx_notice),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (isSplitPart || isClassicDataPart || groupedMolt) {
                                        Text(
                                            stringResource(when {
                                                activeVolumeGroup?.profile == MoltVolumeProfile.CLASSIC_ZIP ->
                                                    R.string.low_space_zip_classic_notice
                                                isClassicDataPart -> R.string.low_space_zip_classic_final_only
                                                isSplitFirst -> R.string.low_space_zip_split_notice
                                                else -> R.string.low_space_zip_split_first_only
                                            }),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        val physicalBytes = activeMoltInspection?.groupBytes
                                        if (activeVolumeGroup != null && physicalBytes != null && lowSpacePlan?.eligible == true) {
                                            Text(
                                                pluralStringResource(
                                                    R.plurals.low_space_zip_split_group, activeVolumeGroup.inodes.size, activeVolumeGroup.inodes.size,
                                                    formatBytes(physicalBytes)
                                                ),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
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
                                        onSelect = pickFolder
                                    )

                                    ExtractOptionVisibility(descriptorSource || needsExistingAccess, animateBounds = false) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            if (descriptorSource) {
                                                val title = when {
                                                    displayAccess.route == LowSpaceRoute.SAF_SOURCE -> R.string.low_space_zip_via_saf
                                                    elevationMode == "root" -> R.string.low_space_zip_via_uid_zero
                                                    elevationMode == "nightzuku" -> R.string.low_space_zip_via_nightzuku
                                                    else -> R.string.low_space_zip_via_shizuku
                                                }
                                                Text(
                                                    stringResource(title),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                if (displayLowSpacePlan?.eligible == false) {
                                                    Text(
                                                        stringResource(R.string.low_space_zip_privileged_not_ready),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            } else if (needsExistingAccess) {
                                                val routeText = when {
                                                    routeCheckFailed -> R.string.low_space_zip_err_access_unavailable
                                                    isSfx -> R.string.low_space_zip_sfx_not_supported
                                                    isSplitFirst || groupedMolt -> R.string.low_space_zip_split_direct_only
                                                    else -> when (elevationMode) {
                                                    "shizuku" -> R.string.low_space_zip_use_shizuku
                                                    "nightzuku" -> R.string.low_space_zip_use_nightzuku
                                                    "root" -> R.string.low_space_zip_use_root
                                                    else -> R.string.low_space_zip_direct_only
                                                    }
                                                }
                                                Text(
                                                    stringResource(routeText),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                    // Single unified Material 3 card for space check + low-space mode (Beta).
                                    ExtractOptionVisibility((canCheck && checkDestination != null) || optionSlots.showMolt, animateBounds = false) {
                                        Column {
                                            Spacer(Modifier.height(2.dp))
                                            UnifiedSpaceAndLowSpaceCard(
                                                canCheckSpace = canCheck && checkDestination != null,
                                                showLowSpaceToggle = optionSlots.showMolt,
                                                lowSpaceToggleEnabled = optionSlots.enableMolt && activeTaskCount == 0,
                                                plan = lowSpacePlan,
                                                lowSpaceEnabled = useLowSpaceMode,
                                                onToggleLowSpace = { checked ->
                                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                    if (checked && !lowSpaceEnabled) {
                                                        showLowSpaceBetaAlert = true
                                                    } else {
                                                        useLowSpaceMode = checked
                                                        if (checked) extractDeleteAfter = false
                                                    }
                                                },
                                                onOpenSpaceCheck = openSpaceCheck,
                                                hasPendingJob = canResumeHere && !journalUpdating,
                                                pendingJobDone = pendingJob?.filesDone ?: 0,
                                                pendingJobTotal = pendingJob?.filesTotal ?: 0,
                                                onResumePending = {
                                                    pendingJob?.let { launchLowSpace(File(it.destDir), resumeOnly = true) }
                                                }
                                            )
                                        }
                                    }

                                    if (offerVolumeFolders) {
                                        TextButton(onClick = {
                                            val initial = file.parentFile ?: currentDir
                                            draftVolumeFolders = (listOf(initial) +
                                                explicitVolumePaths.orEmpty().mapNotNull { it.parentFile }).distinct()
                                        }) {
                                            Text(stringResource(R.string.low_space_zip_volume_folders_title))
                                        }
                                        explicitVolumePaths?.let { selected ->
                                            Text(
                                                stringResource(R.string.low_space_zip_volume_folders_count, selected.size),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            TextButton(onClick = { explicitVolumePaths = null }) {
                                                Text(stringResource(R.string.low_space_zip_volume_folders_auto))
                                            }
                                        }
                                    }
                                }

                                if (recoverySupported && (
                                        pendingStatus == null || pendingStatus == LowSpacePendingStatus.Busy ||
                                            (pendingStatus is LowSpacePendingStatus.Pending && selectedRecovery.selectedCanonical == null)
                                    )
                                ) {
                                    Text(
                                        stringResource(R.string.low_space_zip_recovery_wait),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (pendingStatus is LowSpacePendingStatus.Unreadable) {
                                    Text(
                                        stringResource(if (pendingStatus.partialOutput) R.string.low_space_zip_partial_recovery_notice
                                            else R.string.low_space_zip_unreadable_normal),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (staleRecoveryLaunch) {
                                    Text(
                                        stringResource(R.string.low_space_zip_recovery_changed),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                    if (pendingForThis) {
                                        TextButton(onClick = { reviewedRecoveryLaunch = true }) {
                                            Text(stringResource(R.string.low_space_zip_review_recovery))
                                        }
                                    }
                                }
                                if (pendingForThis) {
                                    Text(
                                        stringResource(
                                            if (lowSpaceEnabled) R.string.low_space_zip_pending_selected
                                            else R.string.low_space_zip_recovery_disabled
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (!staleRecoveryLaunch && recoveryControls.canResume) {
                                        MoltRecordedAccessNotice(pendingJob, currentResumeProbe, onRecheck = { pendingRefresh++ })
                                    }
                                }
                                if (recoveryControls.canRecover && pendingForThis && !staleRecoveryLaunch && !journalUpdating &&
                                    canRollbackMoltRecovery(
                                        pendingStatus, pendingJob.sourceIdentity?.let(::savedLowSpaceActor) != null
                                    )
                                ) {
                                    TextButton(onClick = { rollbackJob = pendingJob }) {
                                        Text(stringResource(R.string.low_space_zip_rollback_title))
                                    }
                                }
                                if (recoveryControls.canRecover && canQuarantine && !journalUpdating) {
                                    if (!pendingForThis) {
                                        Text(
                                            stringResource(R.string.low_space_zip_pending_blocked),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    TextButton(onClick = { quarantineSnapshot = pendingStatus }) {
                                        Text(stringResource(R.string.low_space_zip_quarantine_title))
                                    }
                                }

                                if (recoveryControls.canRecover && visibleSavedRecoveries.isNotEmpty() && !journalUpdating) {
                                    TextButton(onClick = { chooseSavedRecovery = true }) {
                                        Text(stringResource(R.string.low_space_zip_restore_saved))
                                    }
                                }

                                val showMoltDetails = useLowSpaceMode && showLowSpaceOption &&
                                    displayLowSpacePlan?.eligible == true
                                // Fade optional content without interpolating native dialog
                                // height. Measure the real controls at their natural size.
                                ExtractOptionVisibility(!recoveryPanel && (showMoltDetails || (!isSfx && optionSlots.showDelete)), animateBounds = false) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (showMoltDetails) {
                                            if (!descriptorSource && !isSfx && !isSplitPart && !groupedMolt && !displayRetainsMetadata) Row(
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
                                            if (displayRetainsMetadata && !isSfx) {
                                                Text(
                                                    stringResource(
                                                        if (displayLowSpacePlan.hasExecutablePrefix)
                                                            R.string.low_space_zip_preserved_pe
                                                        else R.string.low_space_zip_preserve_metadata
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Text(
                                                text = stringResource(R.string.low_space_zip_confirm_hint),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .clickable(enabled = enableOriginalDeletion) {
                                                        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                        extractDeleteAfter = !extractDeleteAfter
                                                    }
                                                    .padding(vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Checkbox(
                                                    checked = extractDeleteAfter,
                                                    enabled = enableOriginalDeletion,
                                                    onCheckedChange = { extractDeleteAfter = it }
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    stringResource(R.string.browser_delete_after_extraction),
                                                    color = if (enableOriginalDeletion) MaterialTheme.colorScheme.onSurface
                                                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                                )
                                            }
                                            val names = deletionPlan?.names.orEmpty()
                                            if (enableOriginalDeletion && extractDeleteAfter && names.size > 1) {
                                                Text(
                                                    text = names.joinToString("\n"),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                                // Molt supports encrypted archives (ZIP/RAR/7z), including archives whose
                                // payload encryption is not visible until entry extraction. Keep the field
                                // permanently mounted across Standard and Molt so toggling never collapses
                                // or snaps the dialog height.
                                val needsPassword = displayLowSpacePlan?.requiresPassword == true
                                if (!recoveryPanel || pendingForThis) {
                                    Column {
                                        Spacer(Modifier.height(2.dp))
                                        PasswordField(
                                            value = password,
                                            onValueChange = { password = it; passwordRevision++ },
                                            label = stringResource(
                                                if (needsPassword) R.string.browser_password_required
                                                else R.string.browser_password_if_required
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> {
                        val dest = checkDestination
                        val refreshEnabled = if (inspectSpace === defaultInspectSpace && dest != null) {
                            val isScanning = activeTaskCount == 0 && (
                                currentOrdinarySpace == null || (
                                    isLowSpaceArchive && !recoveryPanel &&
                                        !moltExpired &&
                                        !moltBudgetUnavailable && moltQuote == null
                                    )
                                )
                            activeTaskCount == 0 && !isScanning
                        } else {
                            injectedSpaceRefreshEnabled
                        }
                        val pickFolder = rememberDialogChildAction(file.absolutePath to mode) { showFolderPicker = true }
                        SpaceCheckActions(
                            onBack = { mode = ExtractDialogMode.OPTIONS },
                            onChooseFolder = pickFolder,
                            refreshEnabled = refreshEnabled,
                            onRefresh = { spaceRefreshTick++ }
                        )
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
                                mode = ExtractDialogMode.OPTIONS
                            }) { Text(stringResource(R.string.action_ok)) }
                        }
                    }
                    ExtractDialogMode.LOW_SPACE_RUN -> {
                        when (val result = lowSpaceResult) {
                            null -> TextButton(onClick = { lowSpaceTaskId?.let(TaskManager::cancel) }) {
                                Text(stringResource(R.string.low_space_zip_pause))
                            }
                            is LowSpaceRunResult.Paused -> Button(
                                enabled = recoveryControls.canStartFresh || canResumeHere,
                                onClick = {
                                    activeLowSpaceDestination?.let { dest ->
                                        launchLowSpace(dest, resumeOnly = pendingForThis, continuePaused = true)
                                    }
                                }
                            ) { Text(stringResource(R.string.low_space_zip_resume)) }
                            is LowSpaceRunResult.Failed -> {
                                val reviewStandard = !recoveryPanel && !journalUpdating && !isSfx &&
                                    explicitVolumePaths == null && displayAccess != null &&
                                    recoveryControls.canExtractNormally &&
                                    canReviewStandardAfterMoltFailure(result.failure, lowSpaceProgress, pendingStatus)
                                TextButton(onClick = {
                                    if (reviewStandard) {
                                        useLowSpaceMode = false
                                        extractDeleteAfter = false
                                    }
                                    mode = ExtractDialogMode.OPTIONS
                                }) {
                                    Text(stringResource(
                                        if (reviewStandard) R.string.low_space_zip_standard_options
                                        else R.string.archive_back
                                    ))
                                }
                            }
                            else -> TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_ok))
                            }
                        }
                    }
                    ExtractDialogMode.OPTIONS -> {
                        if (preparingOptions) {
                            TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        } else if (recoveryPanel) {
                            if (pendingForThis) {
                                Button(
                                    enabled = canResumeHere && !journalUpdating,
                                    onClick = { launchLowSpace(File(pendingJob.destDir), resumeOnly = true) }
                                ) {
                                    Text(stringResource(
                                        if (pendingJob.finalCleanupAuthorized) R.string.low_space_zip_finish_cleanup
                                        else R.string.low_space_zip_resume
                                    ))
                                }
                            } else {
                                TextButton(onClick = { onPendingExtractChange(null) }) {
                                    Text(stringResource(R.string.action_close))
                                }
                            }
                        } else {
                            val destReady = extractDest != ExtractDest.CUSTOM || extractCustomDir != null
                            val lowReady = !useLowSpaceMode || (
                                showLowSpaceOption && lowSpacePlan?.eligible == true &&
                                    recoveryControls.canStartFresh && !journalUpdating &&
                                    (!lowSpacePlan.requiresPassword || password.isNotEmpty())
                                )
                            Button(
                                enabled = destReady && lowReady && displayAccess != null && !journalUpdating &&
                                    (useLowSpaceMode || (!isSfx && explicitVolumePaths == null && recoveryControls.canExtractNormally)),
                                onClick = {
                                    val dest = when (extractDest) {
                                        ExtractDest.HERE -> extractBaseDir
                                        ExtractDest.NEW_FOLDER -> newFolder
                                        ExtractDest.CUSTOM -> extractCustomDir
                                    } ?: return@Button
                                    if (useLowSpaceMode) {
                                        if (!lowReady || access == null) return@Button
                                        if (isSplitFirst || groupedMolt) {
                                            val inspected = activeMoltInspection ?: return@Button
                                            val identity = inspected.identity ?: return@Button
                                            val group = parseMoltVolumeIdentity(identity) ?: return@Button
                                            val physicalBytes = inspected.groupBytes ?: return@Button
                                            val lengths = inspected.groupLengths ?: return@Button
                                            splitConfirmation = SplitMoltConfirmation(
                                                dest, inspected.request, identity, group.inodes.size, physicalBytes,
                                                lengths, explicitVolumePaths?.map { it.absolutePath }.orEmpty()
                                            )
                                        } else {
                                            launchLowSpace(dest, resumeOnly = false)
                                        }
                                        return@Button
                                    }
                                    if (isSfx) return@Button
                                    val chosenPassword = password
                                    val isNewFolder = extractDest == ExtractDest.NEW_FOLDER
                                    val deleteAfter = deletionPlan?.takeIf {
                                        extractDeleteAfter && recoveryControls.canDeleteOriginal && access?.route == LowSpaceRoute.DIRECT
                                    }
                                    onPendingExtractChange(null)
                                    onExtractionSubmitted(file)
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
                }
            },
            dismissButton = {
                when (mode) {
                    ExtractDialogMode.SPACE_CHECK -> Unit // Back is part of the unified action row.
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
                        if (preparingOptions) Unit
                        else if (recoveryPanel) {
                            if (pendingForThis) {
                                TextButton(onClick = { onPendingExtractChange(null) }) {
                                    Text(stringResource(R.string.action_close))
                                }
                            }
                        } else FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
                        ) {
                            if (!isSfx) {
                                val openPreview = rememberDialogChildAction(file.absolutePath to mode) { vm.openPreview(file) }
                                val openVerify = rememberDialogChildAction(file.absolutePath to mode) {
                                    onInlineVerifyChange(true)
                                    mode = ExtractDialogMode.VERIFY
                                    vm.verifyArchive(file)
                                }
                                TextButton(onClick = openPreview) { Text(stringResource(R.string.browser_preview)) }
                                TextButton(onClick = openVerify) { Text(stringResource(R.string.browser_verify)) }
                            }
                            TextButton(onClick = { onPendingExtractChange(null) }) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    }
                }
            }
        )
    }

    if (showLowSpaceBetaAlert) {
        AlertDialog(
            onDismissRequest = { showLowSpaceBetaAlert = false },
            icon = { Icon(AppSymbols.Warning, null) },
            title = { Text(stringResource(R.string.low_space_zip_beta_title)) },
            text = { Text(stringResource(R.string.low_space_zip_beta_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showLowSpaceBetaAlert = false
                    useLowSpaceMode = true
                    extractDeleteAfter = false
                    scope.launch { settingsRepo.setLowSpaceZipEnabled(true) }
                }) {
                    Text(stringResource(R.string.low_space_zip_beta_enable))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLowSpaceBetaAlert = false }) {
                    Text(stringResource(R.string.action_cancel))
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
            secureContent = true,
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

private data class CheckedArchiveDeletion(val selected: File, val plan: ArchiveDeletionPlan?)

@Composable
internal fun ExtractOptionVisibility(
    visible: Boolean,
    topSpacing: androidx.compose.ui.unit.Dp = 0.dp,
    animateBounds: Boolean = true,
    content: @Composable () -> Unit
) {
    val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val sizeSpec = dialogSizeSpring()
    AnimatedVisibility(
        visible = visible,
        // StableAlertDialog hosts content inside a fixed MATCH_PARENT window.
        // Put optional top spacing inside AnimatedVisibility so unmount has 0px cliff.
        enter = when {
            !motion -> EnterTransition.None
            animateBounds -> fadeIn(tween(150)) + expandVertically(animationSpec = sizeSpec, expandFrom = Alignment.Top)
            else -> fadeIn(tween(150))
        },
        exit = when {
            !motion -> ExitTransition.None
            animateBounds -> fadeOut(tween(100)) + shrinkVertically(animationSpec = sizeSpec, shrinkTowards = Alignment.Top)
            else -> ExitTransition.None
        }
    ) {
        if (topSpacing > 0.dp) {
            Box(modifier = Modifier.fillMaxWidth().padding(top = topSpacing)) { content() }
        } else {
            content()
        }
    }
}

/** Explain route availability without opening a different provider or asking for a password. */
@Composable
private fun MoltRecordedAccessNotice(
    job: PendingLowSpaceJob?,
    probe: MoltResumeRouteProof?,
    onRecheck: () -> Unit,
) {
    if (job == null) return
    val actor = when (job.sourceIdentity?.let(::savedLowSpaceActor)) {
        "saf" -> "SAF"
        "shizuku:2000" -> "Shizuku · UID 2000"
        "shizuku:0" -> "Shizuku · UID 0"
        "nightzuku:2000" -> "Nightzuku · UID 2000"
        "nightzuku:0" -> "Nightzuku · UID 0"
        else -> stringResource(R.string.low_space_zip_recovery_direct_access)
    }
    Text(
        stringResource(R.string.low_space_zip_recovery_recorded_actor, actor),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (probe?.available != true) {
        Text(
            stringResource(when {
                probe == null -> R.string.low_space_zip_recovery_check_access
                probe.issue == MoltRecoveryIssue.DESTINATION_UNAVAILABLE -> R.string.low_space_zip_recovery_destination_unavailable
                probe.issue == MoltRecoveryIssue.DIFFERENT_VOLUME -> R.string.low_space_zip_recovery_destination_volume_changed
                else -> R.string.low_space_zip_recovery_access_unavailable
            }),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (probe != null) {
            TextButton(onClick = onRecheck) { Text(stringResource(R.string.low_space_zip_recovery_recheck_access)) }
        }
    }
}

private data class ExtractRecovery(
    val selected: File,
    val selectedCanonical: String?,
    val status: LowSpacePendingStatus,
    val conflictStatus: LowSpacePendingStatus,
    val saved: List<QuarantinedLowSpaceJob>,
    val revision: Int,
)

private data class ExtractStorageAccess(
    val archive: File,
    val destination: File,
    val elevationMode: String,
    val route: LowSpaceRoute,
    val document: Uri? = null,
    val explicitVolumePaths: List<File>? = null
)

private data class RoutedStorageAccess(val request: Any, val access: ExtractStorageAccess?)

private data class SplitMoltConfirmation(
    val destination: File,
    val inspectionToken: Any,
    val identity: String,
    val volumeCount: Int,
    val totalBytes: Long,
    val volumeLengths: List<Long>,
    val paths: List<String> = emptyList(),
)

private data class VolumeFolderPreview(val request: Any, val scan: MoltVolumeFolderSelection.Scan)

private data class RoutedOrdinarySpace(val request: Any, val result: BrowserOrdinarySpaceResult)
private data class RoutedMoltSpace(val request: Any, val result: SpaceCheckResult)

private data class RoutedLowSpacePlan(
    val request: Any, val access: ExtractStorageAccess, val plan: LowSpacePlan, val identity: String?,
    val groupBytes: Long? = null,
    val groupLengths: List<Long>? = null,
    val checkerBudget: DirectSpaceBudget? = null,
    val checkerSourceCurrent: (() -> Boolean)? = null,
    val checkerDescriptor: MoltDescriptorSpaceEvidence? = null,
    val classicCandidate: Boolean = false,
)

private data class MoltDescriptorSpaceEvidence(val stamp: SpaceStamp, val transportSession: Any)

private fun File.canonicalPathOrNull(): String? = runCatching { canonicalPath }.getOrNull()

/** Do not read a source behind a forced provider or outside the direct storage policy. */
internal suspend fun probeBrowserMoltSfx(
    archive: File,
    volumes: List<AppVolume>,
    providerVolumes: Set<String>,
): MoltSfxSelection? = withContext(Dispatchers.IO) {
    val canonical = archive.canonicalPathOrNull() ?: return@withContext null
    if (moltDirectPathRestricted(archive.absolutePath, canonical) ||
        !archive.canRead() || !archive.canWrite()
    ) return@withContext null
    val onForcedProvider = volumes.any { volume ->
        if (volume.id !in providerVolumes) return@any false
        val root = volume.root.canonicalPathOrNull()?.let(::File)?.toPath() ?: return@any true
        File(canonical).toPath().startsWith(root)
    }
    if (onForcedProvider) return@withContext null
    val probeContext = currentCoroutineContext()
    probeMoltSfx(archive, isCancelled = { !probeContext.isActive })
}

private fun moltDirectPathRestricted(raw: String, canonical: String): Boolean =
    isAndroidSystemPath(raw) || isAndroidSystemPath(canonical) ||
        ((isAndroidDataOrObbPath(raw) || isAndroidDataOrObbPath(canonical)) &&
            !moltLegacyDirectDataPath(canonical, Build.VERSION.SDK_INT, android.os.Process.myUid()))

private fun directMoltPathAllowed(
    file: File, volumes: List<AppVolume>, providerVolumes: Set<String>
): Boolean = runCatching {
    val canonical = file.canonicalPath
    if (moltDirectPathRestricted(file.absolutePath, canonical)) return@runCatching false
    volumes.none { volume ->
        volume.id in providerVolumes && File(canonical).toPath().startsWith(volume.root.canonicalFile.toPath())
    }
}.getOrDefault(false)

/** Only the selected source may be elevated. All publication still uses direct app access. */
private suspend fun classifyExtractStorage(
    grants: SafGrants,
    archive: File,
    destination: File,
    volumes: List<AppVolume>,
    providerVolumes: Set<String>,
    elevationMode: String,
    expectedIdentity: String? = null,
    cleanupJob: PendingLowSpaceJob? = null,
    explicitVolumePaths: List<File>? = null,
): ExtractStorageAccess {
    fun providerOnly(path: String): Boolean = volumes.any { volume ->
        if (volume.id !in providerVolumes) return@any false
        val root = volume.root.canonicalPathOrNull()?.let(::File)?.toPath() ?: return@any true
        File(path).toPath().startsWith(root)
    }

    val source = archive.canonicalPathOrNull()
    val target = destination.canonicalPathOrNull()
    val closest = if (target == null) null else {
        generateSequence(File(target)) { it.parentFile }.firstOrNull { it.exists() }
    }
    val directOutput = target != null && !moltDirectPathRestricted(destination.absolutePath, target) &&
        closest?.isDirectory == true && closest.canWrite()
    val forceProviderSource = source?.let(::providerOnly) == true
    val forceProviderOutput = target?.let(::providerOnly) == true
    val missingFinalCleanup = cleanupJob?.let { job ->
        job.sourceIdentity == expectedIdentity && isMissingMoltFinalCleanup(job, archive)
    } == true
    val recordedVector = expectedIdentity?.let(::parseMoltVolumeIdentity)
    val selectedGroup = explicitVolumePaths ?: if (source != null && recordedVector != null) {
        runCatching { recordedVector.paths(File(source)) }.getOrNull() ?: emptyList()
    } else null
    val groupReady = selectedGroup == null || (selectedGroup.size >= 2 && selectedGroup.all { part ->
        part.isAbsolute && part.canonicalPathOrNull() == part.absolutePath &&
            directMoltPathAllowed(part, volumes, providerVolumes) && part.canRead() && part.canWrite()
    })
    val accessibleSource = source != null && groupReady && (archive.canRead() && archive.canWrite() || missingFinalCleanup)
    val requiredRoute = if (MoltSplitArchiveAccess.isFirst(archive.name) || selectedGroup != null) {
        // A dotted source set must be opened under one direct actor. Never combine
        // partial document or broker capabilities into a destructive volume set.
        LowSpaceRoute.DIRECT
    } else requiredMoltSourceRoute(expectedIdentity)
    // A recorded SAF actor retains priority even if raw path permissions improve.
    val needsProvider = source != null && (requiredRoute == LowSpaceRoute.SAF_SOURCE ||
        (requiredRoute == null && (forceProviderSource || !accessibleSource)))
    val document = if (directOutput && !forceProviderOutput && needsProvider &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        archive.absolutePath == source && !isAndroidSystemPath(source)
    ) SafLowSpaceArchiveAccess.resolveDocument(grants, archive, volumes) else null
    val route = chooseMoltStorageRoute(
        directOutput = directOutput,
        forceProviderOutput = forceProviderOutput,
        forceProviderSource = forceProviderSource,
        safSource = document != null,
        directSource = source != null && !moltDirectPathRestricted(archive.absolutePath, source) && accessibleSource,
        privilegedSource = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            moltRecordedActorCompatible(expectedIdentity, elevationMode) &&
            (elevationMode == "shizuku" || elevationMode == "nightzuku" || elevationMode == "root") &&
            source != null && archive.absolutePath == source &&
            lowSpaceSourceComponents(source, android.os.Process.myUid()) != null &&
            canUseElevatedForPath(source, write = true),
        requiredSourceRoute = requiredRoute
    )
    return ExtractStorageAccess(archive, destination, elevationMode, route, document, explicitVolumePaths?.toList())
}

private fun createBrowserLowSpaceEngine(
    journalDir: File, source: LowSpaceArchiveAccess? = null, expectedDirectIdentity: String? = null,
    onCommittedOutputs: ((List<File>) -> Unit)? = null,
    explicitVolumePaths: List<File>? = null,
    expectedVolumeLengths: List<Long>? = null,
): LowSpaceZipEngine =
    LowSpaceZipEngine(
        journalDir,
        renameNoReplace = { from, to ->
            if (!RustBridge.isLoaded()) 2 else try {
                RustBridge.lowspaceRenameNoReplace(from.absolutePath, to.absolutePath)
            } catch (_: UnsatisfiedLinkError) {
                2
            }
        },
        archiveAccess = source,
        expectedDirectIdentity = expectedDirectIdentity,
        explicitVolumePaths = explicitVolumePaths,
        expectedVolumeLengths = expectedVolumeLengths
    ).also { it.committedOutputObserver = onCommittedOutputs }

private fun recoveryUnavailable() = LowSpaceRecoveryResult.Refused(
    LowSpaceFailure.IO_ERROR, "Recorded or authorized archive access is unavailable"
)

private suspend fun <T : Any> withBrowserLowSpaceEngine(
    resolver: ContentResolver,
    route: ExtractStorageAccess,
    journalDir: File,
    writable: Boolean,
    expectedIdentity: String? = null,
    expectedSplitSize: Long? = null,
    expectedSplitLengths: List<Long>? = null,
    onSplitLengths: ((List<Long>?) -> Unit)? = null,
    onClassicCandidate: (() -> Unit)? = null,
    onCommittedOutputs: ((List<File>) -> Unit)? = null,
    onDescriptorSpaceEvidence: ((MoltDescriptorSpaceEvidence?) -> Unit)? = null,
    action: (LowSpaceZipEngine, File, String?) -> T
): T? {
    fun inspectDescriptor(
        access: LowSpaceArchiveAccess, session: Any, stamp: () -> SpaceStamp?,
    ): T {
        fun current() = if (access.verifyNamedSource()) runCatching(stamp).getOrNull() else null
        val before = if (onDescriptorSpaceEvidence != null) current() else null
        val result = action(
            createBrowserLowSpaceEngine(journalDir, access, onCommittedOutputs = onCommittedOutputs),
            access.archive, access.identity
        )
        if (onDescriptorSpaceEvidence != null) {
            onDescriptorSpaceEvidence(before?.takeIf { it == current() }?.let {
                MoltDescriptorSpaceEvidence(it, session)
            })
        }
        return result
    }

    val savedActor = expectedIdentity?.let(::savedLowSpaceActor)
    if (route.route == LowSpaceRoute.DIRECT) {
        if (savedActor != null) return null
        val canonical = route.archive.canonicalPathOrNull()?.let(::File) ?: return null
        val identity = runCatching {
            directMoltNamedIdentity(canonical, expectedIdentity, route.explicitVolumePaths, onClassicCandidate)
        }.getOrNull() ?: return null
        if (expectedIdentity != null && identity != expectedIdentity) return null
        val vector = parseMoltVolumeIdentity(identity)
        val lengths = if (vector != null) {
            runCatching { vector.namedPhysicalLengths(canonical) }.getOrNull() ?: return null
        } else null
        if (expectedSplitLengths != null && lengths != expectedSplitLengths) return null
        if (expectedSplitSize != null &&
            runCatching { lengths?.fold(0L) { sum, length -> Math.addExact(sum, length) } }.getOrNull() != expectedSplitSize
        ) return null
        onSplitLengths?.invoke(lengths)
        return action(createBrowserLowSpaceEngine(journalDir, expectedDirectIdentity = identity,
            onCommittedOutputs = onCommittedOutputs, explicitVolumePaths = route.explicitVolumePaths,
            expectedVolumeLengths = lengths), route.archive, identity)
    }
    if (route.route == LowSpaceRoute.SAF_SOURCE) {
        val document = route.document ?: return null
        if (expectedIdentity != null && savedActor != "saf") return null
        val access = SafLowSpaceArchiveAccess.open(resolver, document, route.archive, writable) ?: return null
        return access.use {
            if (expectedIdentity != null && access.identity != expectedIdentity) return null
            inspectDescriptor(access, document, access::spaceCheckStamp)
        }
    }
    if (savedActor == "saf") return null
    if (route.route != LowSpaceRoute.PRIVILEGED_SOURCE ||
        (expectedIdentity != null && savedActor == null)
    ) return null
    val requiredActor = when (route.elevationMode) {
        "root" -> {
            if (savedActor != null && savedActor != "shizuku:0" && savedActor != "nightzuku:0") return null
            if (savedActor == "nightzuku:0") "nightzuku:0" else "shizuku:0"
        }
        "shizuku" -> savedActor?.takeIf { it.startsWith("shizuku:") } ?: if (savedActor == null) null else return null
        "nightzuku" -> savedActor?.takeIf { it.startsWith("nightzuku:") } ?: if (savedActor == null) null else return null
        else -> return null
    }
    val canonicalSource = route.archive.canonicalPathOrNull()?.let(::File) ?: return null
    if (route.archive.absolutePath != canonicalSource.absolutePath) return null
    val source = if (route.elevationMode == "nightzuku" || requiredActor == "nightzuku:0") {
        NightzukuEngine.openLowSpaceSource(canonicalSource, writable, requiredActor)
    } else {
        ShizukuEngine.openLowSpaceSource(canonicalSource, writable, requiredActor)
    } ?: return null
    // The adapter owns the client descriptor for this single operation; the engine only borrows it.
    val access = try {
        AndroidLowSpaceArchiveAccess.fromBroker(
            source.archive, source.descriptor, source.actorId, source.device,
            source.inode, source.writable, source::verifyNamedSource
        )
    } catch (e: Exception) {
        bestEffort { source.descriptor.close() }
        return null
    }
    return access.use {
        if (expectedIdentity != null && access.identity != expectedIdentity) return null
        inspectDescriptor(access, source.serviceSession, access::spaceCheckStamp)
    }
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
            vm.cleanupExtractedOriginals(context, deleteAfter) { cleaned ->
                scope.launch {
                    val message = when (cleaned) {
                        ExtractedOriginalCleanup.REMOVED -> R.string.browser_extracted
                        ExtractedOriginalCleanup.KEPT -> R.string.archive_extracted_original_kept
                        ExtractedOriginalCleanup.FAILED -> R.string.archive_extracted_cleanup_failed
                    }
                    snackbar.showSnackbar(context.getString(message))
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
