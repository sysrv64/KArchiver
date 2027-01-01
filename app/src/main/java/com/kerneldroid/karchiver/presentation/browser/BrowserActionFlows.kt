@file:OptIn(ExperimentalMaterial3Api::class)

package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.StableNameSupportingText
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.kerneldroid.karchiver.presentation.components.AdaptiveActionSurface
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.data.ConflictPolicy
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.archive.ArchiveTask
import com.kerneldroid.karchiver.data.archive.TaskKind
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BrowserActionFlows(
    vm: BrowserViewModel,
    state: BrowserUiState,
    selectedItems: List<FileItem>,
    propsFile: File?,
    onPropsFileChange: (File?) -> Unit,
    renameFile: File?,
    onRenameFileChange: (File?) -> Unit,
    showBatchRename: Boolean,
    onDismissBatchRename: () -> Unit,
    openWithFile: File?,
    openWithOriginalFile: File? = null,
    openWithApps: List<ResolveInfo>,
    onOpenWithReady: (File, List<ResolveInfo>) -> Unit,
    onDismissOpenWith: () -> Unit,
    conflict: ConflictRequest?,
    showDeleteConfirm: Boolean,
    onDismissDeleteConfirm: () -> Unit,
    saveIncomingArchives: Boolean,
    externalFile: File?,
    archiveChildOpen: Boolean,
    onExternalHandled: () -> Unit,
    onPendingExtractChange: (File?) -> Unit,
    verify: VerifyUiState,
    activeOp: ArchiveTask?,
    dialogVisible: Boolean,
    verifyActive: Boolean,
    suppressVerifyDialog: Boolean = false,
    createKind: CreateKind?,
    onDismissCreate: () -> Unit,
    snackbar: SnackbarHostState,
    scope: CoroutineScope
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val quoteCopyPath = LocalQuoteCopyPath.current
    val currentExternalFile by rememberUpdatedState(externalFile)

    propsFile?.let { file ->
        val target = remember(file, state.elevationMode) {
            FilePropertiesTarget(
                file = file,
                repo = vm.repository,
                elevated = state.elevationMode != "off",
                elevatedFs = elevationEngineFor(state.elevationMode),
                onRenameRequest = { newName, onDone ->
                    vm.renameFile(file, newName) { r ->
                        scope.launch {
                            snackbar.showSnackbar(
                                if (r.isSuccess) resources.getString(R.string.browser_renamed_to, r.getOrNull()?.name ?: newName)
                                else resources.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_renamed, R.string.browser_could_not_rename)
                                )
                            )
                        }
                        if (r.isSuccess) {
                            if (currentExternalFile == file) onExternalHandled() // The old name no longer exists.
                            onPropsFileChange(null)
                        }
                        onDone(r.map { })
                    }
                },
                onSetModifiedRequest = { millis, onDone -> vm.setFileModified(file, millis, onDone) },
                onChmodRequest = { mode, onDone -> vm.chmodFile(file, mode, onDone) }
            )
        }
        PropertiesSheet(target = target, onDismiss = { onPropsFileChange(null) })
    }

    renameFile?.let { file ->
        var draft by remember(file.absolutePath) {
            mutableStateOf(
                TextFieldValue(
                    text = file.name,
                    selection = initialRenameSelection(file.name, file.isDirectory)
                )
            )
        }
        var submitting by remember(file.absolutePath) { mutableStateOf(false) }
        var submitError by remember(file.absolutePath) { mutableStateOf<String?>(null) }
        val visibleNames = remember(state.items) { state.items.map { it.name }.toSet() }
        val existingNames by produceState(
            initialValue = visibleNames,
            state.currentDir.absolutePath,
            state.elevationMode,
            visibleNames
        ) {
            val fullNames = withContext(Dispatchers.IO) {
                vm.repository.listNames(state.currentDir, elevationEngineFor(state.elevationMode))
            }
            value = if (fullNames.isNotEmpty()) fullNames + visibleNames else visibleNames
        }
        val trimmed = draft.text.trim()
        val hasCollision = nameCollidesWithExisting(trimmed, existingNames, selfName = file.name)
        val errorText = when {
            hasCollision -> stringResource(R.string.browser_name_already_exists)
            submitError != null -> submitError
            else -> null
        }
        // A user tap, not dialog composition, opens the IME. Keep the filename
        // selection in the draft without resizing the window during its first enter.
        AlertDialog(
            stableWidth = true,
            onDismissRequest = { if (!submitting) onRenameFileChange(null) },
            icon = { Icon(AppSymbols.Edit, null) },
            title = { Text(stringResource(R.string.action_rename)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        submitError = null
                    },
                    label = { Text(stringResource(R.string.word_name)) },
                    isError = errorText != null,
                    supportingText = { StableNameSupportingText(errorText) },
                    enabled = !submitting,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    enabled = trimmed.isNotEmpty() && trimmed != file.name && !hasCollision && !submitting,
                    onClick = {
                        submitting = true
                        submitError = null
                        vm.renameFile(file, trimmed) { r ->
                            submitting = false
                            if (r.isSuccess) {
                                onRenameFileChange(null)
                                vm.clearSelection()
                                scope.launch {
                                    snackbar.showSnackbar(
                                        resources.getString(R.string.browser_renamed_to, r.getOrNull()?.name ?: trimmed)
                                    )
                                }
                            } else {
                                submitError = resources.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_renamed, R.string.browser_could_not_rename)
                                )
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_rename)) }
            },
            dismissButton = {
                TextButton(enabled = !submitting, onClick = { onRenameFileChange(null) }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showBatchRename && selectedItems.size > 1) {
        val visibleNames = remember(state.items) { state.items.map { it.name }.toSet() }
        val existingNames by produceState(
            initialValue = visibleNames,
            state.currentDir.absolutePath,
            state.elevationMode,
            visibleNames
        ) {
            val fullNames = withContext(Dispatchers.IO) {
                vm.repository.listNames(state.currentDir, elevationEngineFor(state.elevationMode))
            }
            value = if (fullNames.isNotEmpty()) fullNames + visibleNames else visibleNames
        }
        BatchRenameDialog(
            items = selectedItems,
            existingNames = existingNames,
            onApply = { planned ->
                onDismissBatchRename()
                vm.batchRename(planned) { r ->
                    scope.launch {
                        snackbar.showSnackbar(
                            r.fold(
                                onSuccess = { count ->
                                    resources.getQuantityString(R.plurals.browser_batch_renamed_count, count, count)
                                },
                                onFailure = {
                                    resources.getString(R.string.browser_could_not_rename)
                                }
                            )
                        )
                    }
                }
            },
            onDismiss = onDismissBatchRename
        )
    }

    if (openWithFile != null) {
        OpenWithDialog(
            apps = openWithApps,
            packageManager = context.packageManager,
            onDismiss = {
                onDismissOpenWith()
                scope.launch(Dispatchers.IO) { ShareStaging.discard(context.cacheDir, openWithFile) }
            },
            onPick = { app ->
                val mime = if (openWithFile.isDirectory) "*/*"
                else FormatRegistry.forExtension(openWithFile.extension).mime
                launchOpenWith(context, openWithFile, mime, app, originalFile = openWithOriginalFile).onFailure {
                    scope.launch(Dispatchers.IO) { ShareStaging.discard(context.cacheDir, openWithFile) }
                    scope.launch { snackbar.showSnackbar(resources.getString(R.string.browser_cannot_open_with)) }
                }
                onDismissOpenWith()
            }
        )
    }

    if (conflict != null) {
        val itemCount = conflict.names.size
        AlertDialog(
            onDismissRequest = { vm.dismissConflict() },
            icon = { Icon(AppSymbols.ContentCopy, null) },
            title = {
                Text(pluralStringResource(R.plurals.browser_conflict_items_exist, itemCount, itemCount))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.browser_destination_contains),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (conflict is ConflictRequest.Paste) {
                        Text(conflict.destDir.absolutePath, style = MaterialTheme.typography.labelMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    conflict.names.take(5).forEach { name ->
                        Text(
                            text = stringResource(R.string.browser_bullet_item, name),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (itemCount > 5) {
                        Text(
                            text = pluralStringResource(R.plurals.browser_and_more, itemCount - 5, itemCount - 5),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.SKIP) }) {
                        Text(stringResource(R.string.word_skip))
                    }
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.KEEP_BOTH) }) {
                        Text(stringResource(R.string.word_keep_both))
                    }
                    TextButton(onClick = { vm.resolveConflict(ConflictPolicy.REPLACE) }) {
                        Text(stringResource(R.string.word_replace))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissConflict() }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showDeleteConfirm) {
        val count = state.selected.size
        val trash = state.trashEnabled
        AlertDialog(
            onDismissRequest = onDismissDeleteConfirm,
            title = {
                Text(
                    if (trash) {
                        pluralStringResource(R.plurals.browser_move_to_trash_title, count, count)
                    } else {
                        pluralStringResource(R.plurals.browser_delete_title, count, count)
                    }
                )
            },
            text = {
                Text(
                    stringResource(
                        if (trash) R.string.browser_trash_restore_hint else R.string.browser_delete_irreversible
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDismissDeleteConfirm()
                    vm.deleteSelection { r ->
                        showDeleteResultSnackbar(context, scope, snackbar, vm, trash, r)
                    }
                }) { Text(stringResource(if (trash) R.string.action_move else R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteConfirm) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    var savePicker by rememberSaveable { mutableStateOf<File?>(null) }
    LaunchedEffect(vm, snackbar) {
        for (result in vm.incomingSaveResults) {
            val saved = result.saved
            val response = snackbar.showSnackbar(
                message = if (saved != null) resources.getString(R.string.browser_incoming_saved, saved.absolutePath)
                    else resources.getString(R.string.browser_incoming_save_failed),
                actionLabel = resources.getString(
                    if (saved != null) R.string.browser_incoming_open_folder else R.string.browser_incoming_retry
                ),
                duration = SnackbarDuration.Long
            )
            if (response == SnackbarResult.ActionPerformed) {
                if (saved != null) saved.parentFile?.let(vm::navigateTo)
                else savePicker = result.source
            }
        }
    }
    val verifyFile = verify.file
    val showStandaloneVerify = !suppressVerifyDialog && verifyFile != null &&
        (verify.isLoading || verifyActive || verify.report != null || verify.error != null)
    // The incoming file owns the action surface. Opening a child hides the surface, it does
    // not consume the file. The child owns Back until it is actually dismissed.
    val childOpen = archiveChildOpen || propsFile != null || openWithFile != null || showStandaloneVerify ||
        (savePicker != null && saveIncomingArchives) || conflict != null || (activeOp != null && dialogVisible)
    val sheetGeneration = remember(externalFile, childOpen) { Any() }
    val latestSheetGeneration by rememberUpdatedState(sheetGeneration)
    if (externalFile != null && !childOpen) key(externalFile) {
        val file = externalFile
        val sheetScope = rememberCoroutineScope()
        AdaptiveActionSurface(
            onDismiss = {
                // A dismissal callback from the outgoing window must not
                // consume the input, especially while Preview is taking focus.
                if (latestSheetGeneration === sheetGeneration && currentExternalFile == file &&
                    vm.preview.value.file != file && vm.verify.value.file != file
                ) onExternalHandled()
            },
            skipPartiallyExpanded = true
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    file.parentFile?.absolutePath ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(8.dp))
                if (FormatRegistry.isArchiveFile(file.name)) {
                    SheetActionRow(AppSymbols.Visibility, stringResource(R.string.browser_preview)) {
                        vm.openPreview(file)
                    }
                    SheetActionRow(AppSymbols.FolderOpen, stringResource(R.string.action_extract)) {
                        onPendingExtractChange(file)
                    }
                    if (saveIncomingArchives) {
                        SheetActionRow(AppSymbols.Download, stringResource(R.string.browser_save_incoming)) {
                            savePicker = file
                        }
                    }
                    SheetActionRow(AppSymbols.Verified, stringResource(R.string.browser_verify)) {
                        vm.verifyArchive(file)
                    }
                } else {
                    SheetActionRow(AppSymbols.Description, stringResource(R.string.action_open)) {
                        vm.openFile(context, file)
                    }
                }
                SheetActionRow(AppSymbols.OpenInNew, stringResource(R.string.action_open_with)) {
                    sheetScope.launch {
                        val resolved = prepareFileForExternal(context, file, vm::stageFileForExternal).getOrNull()
                        if (resolved == null) {
                            snackbar.showSnackbar(resources.getString(R.string.browser_cannot_open_with))
                        } else {
                            val mime = FormatRegistry.forExtension(resolved.extension).mime
                            onOpenWithReady(resolved, queryOpenWith(context, resolved, mime))
                        }
                    }
                }
                SheetActionRow(AppSymbols.Share, stringResource(R.string.action_share)) {
                    sheetScope.launch {
                        shareFiles(context, listOf(file), vm::stageFileForExternal).onFailure {
                            snackbar.showSnackbar(resources.getString(R.string.browser_cannot_share))
                        }
                    }
                }
                SheetActionRow(AppSymbols.Info, stringResource(R.string.action_properties)) {
                    onPropsFileChange(file)
                }
                SheetActionRow(AppSymbols.ContentCopy, stringResource(R.string.browser_copy_path)) {
                    copyPaths(context, listOf(file), quoteCopyPath)
                }
            }
        }
    }

    val picking = savePicker
    if (picking != null && saveIncomingArchives) {
        FolderPickerDialog(
            startDir = safeExtractBaseDirFast(context, picking, state.currentDir),
            saveName = picking.name,
            vm = vm,
            onPick = { destination ->
                savePicker = null
                if (externalFile == picking) onExternalHandled()
                vm.saveIncomingArchive(picking, destination)
            },
            onDismiss = { savePicker = null }
        )
    }

    if (showStandaloneVerify) {
        var verifyPassword by remember(verifyFile.absolutePath, verify.attempt) { mutableStateOf("") }
        val isBusy = verify.isLoading || verifyActive
        val verifyReport = verify.report
        val verifyError = verify.error
        val needsVerifyPassword = !isBusy && ((verifyReport?.passwordRequired == true) ||
            verifyError == R.string.browser_password_required || verifyError == R.string.browser_wrong_password)
        AlertDialog(
            secureContent = true,
            stableWidth = true,
            onDismissRequest = { if (!isBusy) vm.closeVerify() },
            icon = {
                Icon(
                    when {
                        isBusy -> AppSymbols.Verified
                        verifyReport != null && verifyReport.ok -> AppSymbols.Verified
                        else -> AppSymbols.ErrorOutline
                    },
                    null
                )
            },
            title = {
                Text(
                    if (isBusy) stringResource(R.string.browser_working_with_archive) else verifyFile.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                VerifyDialogBody(
                    verify = verify,
                    isBusy = isBusy,
                    password = verifyPassword,
                    onPasswordChange = { verifyPassword = it },
                    onSubmitPassword = { entered ->
                        verifyPassword = ""
                        vm.verifyArchive(verifyFile, entered)
                    }
                )
            },
            confirmButton = {
                when {
                    isBusy -> TextButton(onClick = { vm.cancelArchiveOp() }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                    needsVerifyPassword -> Button(
                        onClick = {
                            val entered = verifyPassword
                            verifyPassword = ""
                            vm.verifyArchive(verifyFile, entered)
                        },
                        enabled = verifyPassword.isNotEmpty()
                    ) { Text(stringResource(R.string.browser_verify_with_password)) }
                    else -> TextButton(onClick = vm::closeVerify) {
                        Text(stringResource(R.string.action_ok))
                    }
                }
            },
            dismissButton = if (needsVerifyPassword) {
                { TextButton(onClick = vm::closeVerify) { Text(stringResource(R.string.action_cancel)) } }
            } else null
        )
    }

    ActiveTaskBannerDialog(
        vm = vm,
        activeOp = activeOp,
        dialogVisible = dialogVisible
    )

    createKind?.let { kind ->
        var submitting by remember(kind) { mutableStateOf(false) }
        var submitError by remember(kind) { mutableStateOf<String?>(null) }
        val visibleNames = remember(state.items) { state.items.map { it.name }.toSet() }
        val existingNames by produceState(
            initialValue = visibleNames,
            state.currentDir.absolutePath,
            state.elevationMode,
            visibleNames
        ) {
            val fullNames = withContext(Dispatchers.IO) {
                vm.repository.listNames(state.currentDir, elevationEngineFor(state.elevationMode))
            }
            value = if (fullNames.isNotEmpty()) fullNames + visibleNames else visibleNames
        }
        CreateNameDialog(
            kind = kind,
            existingNames = existingNames,
            isSubmitting = submitting,
            submitError = submitError,
            onInputChange = { submitError = null },
            onConfirm = { name ->
                submitting = true
                submitError = null
                if (kind == CreateKind.FOLDER) {
                    vm.createFolder(name) { r ->
                        submitting = false
                        if (r.isSuccess) {
                            onDismissCreate()
                            scope.launch {
                                val res = snackbar.showSnackbar(
                                    message = resources.getString(R.string.browser_folder_created),
                                    actionLabel = resources.getString(R.string.action_undo),
                                    duration = SnackbarDuration.Short
                                )
                                if (res == SnackbarResult.ActionPerformed) {
                                    vm.undo()
                                }
                            }
                        } else {
                            submitError = resources.getString(
                                vm.archiveOpMessage(
                                    r.exceptionOrNull(),
                                    R.string.browser_folder_created,
                                    R.string.browser_create_folder_failed
                                )
                            )
                        }
                    }
                } else {
                    vm.createFile(name) { r ->
                        submitting = false
                        if (r.isSuccess) {
                            onDismissCreate()
                            scope.launch {
                                val res = snackbar.showSnackbar(
                                    message = resources.getString(R.string.browser_file_created),
                                    actionLabel = resources.getString(R.string.action_undo),
                                    duration = SnackbarDuration.Short
                                )
                                if (res == SnackbarResult.ActionPerformed) {
                                    vm.undo()
                                }
                            }
                        } else {
                            submitError = resources.getString(
                                vm.archiveOpMessage(
                                    r.exceptionOrNull(),
                                    R.string.browser_file_created,
                                    R.string.browser_create_file_failed
                                )
                            )
                        }
                    }
                }
            },
            onDismiss = onDismissCreate
        )
    }
}

internal fun nameCollidesWithExisting(
    trimmedName: String,
    existingNames: Set<String>,
    selfName: String? = null
): Boolean {
    if (trimmedName.isEmpty()) return false
    // Exclude only the source entry, not a distinct sibling with different casing.
    if (trimmedName == selfName) return false
    return trimmedName in existingNames
}

private val VerifyDialogEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)

@Composable
internal fun VerifyDialogBody(
    verify: VerifyUiState,
    isBusy: Boolean,
    password: String,
    onPasswordChange: (String) -> Unit,
    onSubmitPassword: (String) -> Unit
) {
    val verifyReport = verify.report
    val verifyError = verify.error
    val stage = when {
        isBusy -> 0
        verifyError != null && verifyError != R.string.browser_password_required && verifyError != R.string.browser_wrong_password -> 1
        verifyReport == null && verifyError == null -> 1
        verifyReport != null && !verifyReport.passwordRequired && verifyReport.ok -> 2
        verifyReport != null && !verifyReport.passwordRequired -> 3
        else -> 4
    }
    AnimatedContent(
        targetState = stage,
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopStart,
        transitionSpec = {
            if (KArchiverMotion.enabled) {
                (fadeIn(animationSpec = tween(160, easing = VerifyDialogEasing)) togetherWith
                    fadeOut(animationSpec = tween(90)))
                    .using(null)
            } else {
                (EnterTransition.None togetherWith ExitTransition.None)
                    .using(null)
            }
        },
        label = "verifyStage"
    ) { s ->
        when (s) {
            0 -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.browser_verifying_archive))
            }
            1 -> Text(
                stringResource(verifyError ?: R.string.browser_verification_failed)
            )
            2 -> Text(
                pluralStringResource(
                    R.plurals.browser_archive_ok,
                    verifyReport?.entries ?: 0,
                    verifyReport?.entries ?: 0
                )
            )
            3 -> {
                val report = verifyReport ?: return@AnimatedContent
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(pluralStringResource(R.plurals.browser_archive_damaged, report.entries, report.failures.size, report.entries))
                    report.failures.take(5).forEach { failure ->
                        Text(
                            stringResource(R.string.browser_failure_line, failure.name, failure.reason),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (report.failures.size > 5) {
                        Text(
                            pluralStringResource(
                                R.plurals.browser_and_more_failures,
                                report.failures.size - 5,
                                report.failures.size - 5
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(verifyError ?: R.string.browser_password_required),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (verifyError == R.string.browser_wrong_password) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface
                )
                PasswordField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = stringResource(R.string.word_password),
                    isError = verifyError == R.string.browser_wrong_password,
                    onDone = {
                        if (password.isNotEmpty()) {
                            onSubmitPassword(password)
                        }
                    }
                )
            }
        }
    }
}

@Composable
internal fun ActiveTaskBannerDialog(
    vm: BrowserViewModel,
    activeOp: ArchiveTask?,
    dialogVisible: Boolean
) {
    if (activeOp == null || !dialogVisible) return
    val context = LocalContext.current

    val hasTotal = activeOp.total > 0L
    val fraction = activeOp.fraction ?: 0f
    val percent = (fraction * 100).toInt()
    val titleRes = when (activeOp.kind) {
        TaskKind.COMPRESS -> R.string.browser_compressing
        TaskKind.EXTRACT -> R.string.browser_extracting
        TaskKind.COPY -> R.string.browser_copying
        TaskKind.MOVE -> R.string.browser_moving
    }
    AlertDialog(
        stableWidth = true,
        onDismissRequest = {},
        title = { Text(stringResource(titleRes)) },
        text = {
            DialogScrollColumn(spacing = 12.dp) {
                Text(activeOp.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (hasTotal) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(
                            R.string.browser_progress_of,
                            formatBytes(activeOp.done),
                            formatBytes(activeOp.total),
                            percent
                        ),
                        minLines = 2
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.browser_working), minLines = 2)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.hideProgressDialog() }) { Text(stringResource(R.string.browser_hide)) }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelArchiveOp(context) }) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

internal fun showDeleteResultSnackbar(
    context: Context,
    scope: CoroutineScope,
    snackbar: SnackbarHostState,
    vm: BrowserViewModel,
    trash: Boolean,
    result: Result<*>
) {
    scope.launch {
        val res = snackbar.showSnackbar(
            message = if (result.isSuccess) {
                context.getString(if (trash) R.string.browser_moved_to_trash else R.string.browser_deleted)
            } else {
                val error = result.exceptionOrNull()
                if (error is com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied) {
                    context.getString(com.kerneldroid.karchiver.data.archive.moltMutationMessageRes(error))
                } else error?.message ?: context.getString(R.string.browser_delete_failed)
            },
            actionLabel = if (result.isSuccess) context.getString(R.string.action_undo) else null,
            duration = SnackbarDuration.Short
        )
        if (res == SnackbarResult.ActionPerformed) {
            vm.undo()
        }
    }
}

internal fun launchDropUris(
    context: Context,
    scope: CoroutineScope,
    snackbar: SnackbarHostState,
    vm: BrowserViewModel,
    elevationMode: String,
    uris: List<Uri>,
    targetDir: File,
    onComplete: () -> Unit
) {
    val completed = java.util.concurrent.atomic.AtomicBoolean(false)
    val finish = { if (completed.compareAndSet(false, true)) onComplete() }
    scope.launch {
        val copied = try {
            withContext(Dispatchers.IO) {
                var count = 0
                val elevated = elevationEngineFor(elevationMode)
                if (!targetDir.isDirectory && elevated == null) return@withContext 0
                val targetCanonical = runCatching { targetDir.canonicalPath }.getOrDefault(targetDir.absolutePath)
                val incomingCacheCanonical = runCatching { File(context.cacheDir, "incoming").canonicalPath }.getOrNull()
                for (uri in uris) {
                    val source = runCatching { IncomingUriResolver.resolve(context, uri) }.getOrNull() ?: continue
                    val sourceCanonical = runCatching { source.canonicalPath }.getOrDefault(source.absolutePath)
                    val isStagedIncoming = incomingCacheCanonical != null &&
                        sourceCanonical.startsWith(incomingCacheCanonical + File.separator)
                    try {
                        if (!source.exists()) continue
                        val parentCanonical = source.parentFile?.let { p ->
                            runCatching { p.canonicalPath }.getOrDefault(p.absolutePath)
                        }
                        if (sourceCanonical == targetCanonical ||
                            parentCanonical == targetCanonical ||
                            (source.isDirectory && targetCanonical.startsWith(sourceCanonical + File.separator))
                        ) {
                            continue
                        }
                        val result = vm.repository.copy(
                            sources = listOf(source),
                            destDir = targetDir,
                            policy = ConflictPolicy.KEEP_BOTH,
                            elevated = elevated
                        )
                        if (result.isSuccess) count++
                    } finally {
                        if (isStagedIncoming) {
                            bestEffort {
                                source.delete()
                                source.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
                            }
                        }
                    }
                }
                if (count > 0) {
                    MediaScanHelper.scanTree(context, targetDir)
                }
                count
            }
        } finally {
            finish()
        }
        if (copied > 0) {
            vm.refresh(silent = true)
            snackbar.showSnackbar(context.getString(R.string.browser_pasted))
        } else {
            snackbar.showSnackbar(context.getString(R.string.browser_paste_failed))
        }
    }.invokeOnCompletion { finish() }
}
