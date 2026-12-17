package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.Build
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
import com.kerneldroid.karchiver.data.space.LocalVolume
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.data.space.inspectLocalArchive
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ExtractDest { HERE, NEW_FOLDER, CUSTOM }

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

    var extractPasswordRetry by remember { mutableStateOf<ExtractPasswordRetry?>(null) }
    var extractLimitRetry by remember { mutableStateOf<ExtractLimitRetry?>(null) }
    var extractDest by remember(pendingExtract?.absolutePath) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var extractCustomDir by remember(pendingExtract?.absolutePath) { mutableStateOf<File?>(null) }
    var extractDeleteAfter by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }
    var showFolderPicker by remember(pendingExtract?.absolutePath) { mutableStateOf(false) }

    pendingExtract?.let { file ->
        var checkingSpace by remember(file.absolutePath) { mutableStateOf(false) }
        var password by remember(file.absolutePath) { mutableStateOf("") }
        val isTempCacheCopy by produceState(
            initialValue = isInsideCacheDirFast(context, file),
            file.absolutePath
        ) {
            value = withContext(Dispatchers.IO) { isInsideCacheDir(context, file) }
        }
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
        if (canCheck && checkingSpace && checkDestination != null) {
            // Replace this dialog, rather than offering Extract beside a possibly stale number.
            // The picker below stays the normal picker. Returning always starts a new check.
            if (!showFolderPicker) {
                val roots by vm.volumes.collectAsStateWithLifecycle()
                val grants by vm.safGrants.collectAsStateWithLifecycle()
                val forced by vm.forcedSaf.collectAsStateWithLifecycle()
                val state by vm.state.collectAsStateWithLifecycle()
                val active by vm.activeTaskCount.collectAsStateWithLifecycle()
                val request = SpaceCheckRequest(
                    archive = file,
                    destination = checkDestination,
                    volumes = roots.map { LocalVolume(it.id, it.root) },
                    providerVolumes = grants.keys + forced,
                    excludedRoots = listOfNotNull(vm.repository.tempDir, File(context.applicationInfo.dataDir)),
                    elevated = state.elevationMode != "off",
                    activeWork = active > 0
                )
                SpaceCheckDialog(
                    request = request,
                    onDismiss = { checkingSpace = false },
                    onChooseFolder = { showFolderPicker = true },
                    inspect = inspectSpace
                )
            }
            return@let
        }
        AlertDialog(
            onDismissRequest = { onPendingExtractChange(null) },
            icon = { Icon(AppSymbols.FolderOpen, null) },
            title = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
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
                    if (!isTempCacheCopy) {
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
                    }
                    Spacer(Modifier.height(4.dp))
                    PasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = stringResource(R.string.browser_password_if_required)
                    )
                }
            },
            confirmButton = {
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
                        val deleteAfter = if (isTempCacheCopy) false else extractDeleteAfter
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
                                if (r.isSuccess && deleteAfter) {
                                    deleteArchiveWithSplitVolumes(context, vm, scope, file)
                                }
                                scope.launch {
                                    snackbar.showSnackbar(
                                        context.getString(
                                            vm.archiveOpMessage(err, R.string.browser_extracted, R.string.browser_extraction_failed)
                                        )
                                    )
                                }
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_extract)) }
            },
            dismissButton = {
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
                    if (r.isSuccess && retry.deleteAfter) {
                        deleteArchiveWithSplitVolumes(context, vm, scope, retry.file)
                    }
                    scope.launch {
                        snackbar.showSnackbar(
                            context.getString(
                                vm.archiveOpMessage(err, R.string.browser_extracted, R.string.browser_extraction_failed)
                            )
                        )
                    }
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
                        if (r.isSuccess && req.deleteAfter) {
                            deleteArchiveWithSplitVolumes(context, vm, scope, req.file)
                        }
                        scope.launch {
                            snackbar.showSnackbar(
                                context.getString(
                                    vm.archiveOpMessage(r.exceptionOrNull(), R.string.browser_extracted, R.string.browser_extraction_failed)
                                )
                            )
                        }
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

internal fun deleteArchiveWithSplitVolumes(
    context: Context,
    vm: BrowserViewModel,
    scope: CoroutineScope,
    target: File
) {
    scope.launch {
        val inCache = withContext(Dispatchers.IO) { isInsideCacheDir(context, target) }
        if (inCache) return@launch
        val volumes = withContext(Dispatchers.IO) { collectSplitArchiveVolumes(target) }
        if (volumes.isNotEmpty()) {
            vm.deleteFiles(volumes)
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

internal fun collectSplitArchiveVolumes(file: File): List<File> {
    val parent = file.parentFile ?: return listOf(file)
    val siblings = parent.listFiles()?.filter { it.isFile } ?: return listOf(file)
    val name = file.name
    val lower = name.lowercase(Locale.US)
    val matched = LinkedHashMap<String, File>()

    fun addAll(predicate: (String) -> Boolean) {
        for (candidate in siblings) {
            if (predicate(candidate.name.lowercase(Locale.US))) {
                matched[candidate.absolutePath] = candidate
            }
        }
    }

    val zipDotIdx = lower.lastIndexOf(".zip.")
    val sevenDotIdx = lower.lastIndexOf(".7z.")
    val partRarMatch = Regex("^(.+)\\.part\\d+\\.rar$").matchEntire(lower)
    val zSplitMatch = Regex("^(.+)\\.z\\d+$").matchEntire(lower)
    val rSplitMatch = Regex("^(.+)\\.r\\d{2,}$").matchEntire(lower)

    when {
        zipDotIdx >= 0 && lower.substring(zipDotIdx + 5).let { it.isNotEmpty() && it.all(Char::isDigit) } -> {
            val prefix = lower.substring(0, zipDotIdx + 5)
            addAll { n -> n.startsWith(prefix) && n.substring(prefix.length).let { it.isNotEmpty() && it.all(Char::isDigit) } }
        }
        sevenDotIdx >= 0 && lower.substring(sevenDotIdx + 4).let { it.isNotEmpty() && it.all(Char::isDigit) } -> {
            val prefix = lower.substring(0, sevenDotIdx + 4)
            addAll { n -> n.startsWith(prefix) && n.substring(prefix.length).let { it.isNotEmpty() && it.all(Char::isDigit) } }
        }
        partRarMatch != null -> {
            val base = Regex.escape(partRarMatch.groupValues[1])
            val siblingRegex = Regex("^$base\\.part\\d+\\.rar$")
            addAll { n -> siblingRegex.matches(n) }
        }
        zSplitMatch != null -> {
            val base = zSplitMatch.groupValues[1]
            val zRegex = Regex("^${Regex.escape(base)}\\.z\\d+$")
            addAll { n -> zRegex.matches(n) || n == "$base.zip" }
        }
        lower.endsWith(".zip") -> {
            val base = lower.removeSuffix(".zip")
            val zRegex = Regex("^${Regex.escape(base)}\\.z\\d+$")
            val hasZParts = siblings.any { zRegex.matches(it.name.lowercase(Locale.US)) }
            if (hasZParts) {
                addAll { n -> zRegex.matches(n) || n == lower }
            }
        }
        rSplitMatch != null -> {
            val base = rSplitMatch.groupValues[1]
            val rRegex = Regex("^${Regex.escape(base)}\\.r\\d{2,}$")
            addAll { n -> rRegex.matches(n) || n == "$base.rar" }
        }
        lower.endsWith(".rar") -> {
            val base = lower.removeSuffix(".rar")
            val rRegex = Regex("^${Regex.escape(base)}\\.r\\d{2,}$")
            val hasRParts = siblings.any { rRegex.matches(it.name.lowercase(Locale.US)) }
            if (hasRParts) {
                addAll { n -> rRegex.matches(n) || n == lower }
            }
        }
    }

    if (file.absolutePath !in matched) {
        matched[file.absolutePath] = file
    }
    return matched.values.toList()
}
