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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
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

    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by remember(pendingExtract?.absolutePath) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by remember(pendingExtract?.absolutePath) { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var showFolderPicker by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }

    pendingExtract?.let { file ->
        var checkingSpace by remember(file.absolutePath) { mutableStateOf(false) }
        var password by remember(file.absolutePath) { mutableStateOf("") }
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
        val canCheck = BuildConfig.BRIDGE_SPACE_CHECK && spaceCheckEnabled && Build.VERSION.SDK_INT >= 27 &&
            file.name.endsWith(".zip", ignoreCase = true) && password.isEmpty() && !extractDeleteAfter
        val showLowSpaceAction = lowSpaceEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            file.name.endsWith(".zip", ignoreCase = true) && password.isEmpty() && !extractDeleteAfter
        val showSpaceCheck = canCheck && checkingSpace && checkDestination != null
        if (showFolderPicker) {
            return@let
        }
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
        AlertDialog(
            onDismissRequest = {
                if (showSpaceCheck) checkingSpace = false else onPendingExtractChange(null)
            },
            icon = { Icon(AppSymbols.FolderOpen, null) },
            title = {
                Text(
                    text = if (showSpaceCheck) stringResource(R.string.bridge_check_space) else file.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                AnimatedContent(
                    targetState = showSpaceCheck,
                    contentAlignment = Alignment.TopStart,
                    transitionSpec = {
                        if (KArchiverMotion.enabled) {
                            (fadeIn(animationSpec = tween(180, easing = ExtractDialogEasing)) togetherWith
                                fadeOut(animationSpec = tween(100)))
                                .using(SizeTransform(clip = true) { _, _ -> tween(220, easing = ExtractDialogEasing) })
                        } else {
                            (EnterTransition.None togetherWith ExitTransition.None)
                                .using(SizeTransform(clip = true) { _, _ -> snap() })
                        }
                    },
                    label = "extractOrSpaceCheck"
                ) { inSpaceCheck ->
                    if (inSpaceCheck && spaceRequest != null) {
                        // Keep a single AlertDialog window so switching never tears down or flashes the dialog.
                        SpaceCheckContent(
                            request = spaceRequest,
                            onPauseDismiss = { checkingSpace = false },
                            inspect = inspectSpace
                        )
                    } else {
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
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
                            if (canCheck && checkDestination != null) {
                                TextButton(onClick = { checkingSpace = true }) {
                                    Text(stringResource(R.string.bridge_check_space))
                                }
                            }
                            if (showLowSpaceAction) {
                                TextButton(onClick = {
                                    onPendingExtractChange(null)
                                    context.startActivity(
                                        android.content.Intent(
                                            context,
                                            dev.samy.downloads.DownloadsActivity::class.java
                                        )
                                    )
                                }) {
                                    Text(stringResource(R.string.low_space_zip_extract_action))
                                }
                            }
                            if (deletionPlan != null) {
                                Spacer(Modifier.height(4.dp))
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
                            Spacer(Modifier.height(4.dp))
                            PasswordField(
                                value = password,
                                onValueChange = { password = it },
                                label = stringResource(R.string.browser_password_if_required)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (showSpaceCheck) {
                    TextButton(onClick = { showFolderPicker = true }) {
                        Text(stringResource(R.string.bridge_choose_folder))
                    }
                } else {
                    Button(
                        enabled = extractDest != ExtractDest.CUSTOM || extractCustomDir != null,
                        onClick = {
                            val chosenPassword = password
                            val dest = when (extractDest) {
                                ExtractDest.HERE -> extractBaseDir
                                ExtractDest.NEW_FOLDER -> newFolder
                                ExtractDest.CUSTOM -> extractCustomDir
                            } ?: return@Button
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
            },
            dismissButton = {
                if (showSpaceCheck) {
                    TextButton(onClick = { checkingSpace = false }) {
                        Text(stringResource(R.string.bridge_back))
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            onPendingExtractChange(null)
                            vm.openPreview(file)
                        }) { Text(stringResource(R.string.browser_preview)) }
                        TextButton(onClick = {
                            onPendingExtractChange(null)
                            vm.verifyArchive(file)
                        }) { Text(stringResource(R.string.browser_verify)) }
                        TextButton(onClick = { onPendingExtractChange(null) }) { Text(stringResource(R.string.action_cancel)) }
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
            onDismissRequest = {
                extractLimitRetry = null
            },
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
                    vm.startExtractTo(context, req.file, req.dest, req.password, relaxLimits = true) { r, resolvedDest ->
                        reportExtraction(context, vm, scope, snackbar, r, req.deleteAfter)
                    }
                }) { Text(stringResource(R.string.browser_extract_limit_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    extractLimitRetry = null
                }) {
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
