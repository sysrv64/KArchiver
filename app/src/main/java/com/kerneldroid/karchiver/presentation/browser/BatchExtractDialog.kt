package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.KArchiverApp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

private val splitNumberedRegex = Regex("""^(.+\.(?:zip|7z)\.)([0-9]+)$""")
private val splitRarPartRegex = Regex("""^(.+\.part)([0-9]+)\.rar$""")
private val splitClassicRegex = Regex("""^(.+)\.([zr])([0-9]{2,})$""")

private data class SplitSelectionKey(
    val parent: String,
    val family: String,
    val priority: Int,
    val index: Int
)

private data class BatchPasswordPrompt(
    val archive: File,
    val errorRes: Int,
    val isWrong: Boolean,
    val deferred: CompletableDeferred<String?>
)

private fun splitSelectionKey(file: File): SplitSelectionKey? {
    val parent = file.parent.orEmpty()
    val name = file.name.lowercase(Locale.ROOT)
    splitNumberedRegex.matchEntire(name)?.destructured?.let { (prefix, digits) ->
        return SplitSelectionKey(parent, "num:$prefix", 1, digits.toIntOrNull() ?: Int.MAX_VALUE)
    }
    splitRarPartRegex.matchEntire(name)?.destructured?.let { (prefix, digits) ->
        return SplitSelectionKey(parent, "part:$prefix", 1, digits.toIntOrNull() ?: Int.MAX_VALUE)
    }
    splitClassicRegex.matchEntire(name)?.destructured?.let { (stem, letter, digits) ->
        val ext = if (letter == "r") "rar" else "zip"
        return SplitSelectionKey(parent, "classic:$stem.$ext", 1, digits.toIntOrNull() ?: Int.MAX_VALUE)
    }
    if (name.endsWith(".zip") || name.endsWith(".rar")) {
        return SplitSelectionKey(parent, "classic:$name", 0, 0)
    }
    return null
}

/**
 * Collapses multiple selected volumes of the same split archive into a single primary volume
 * (preferring the `.zip`/`.rar` anchor or the lowest numbered part) while preserving order.
 */
internal fun dedupeSplitArchiveSelections(files: List<File>): List<File> {
    if (files.size <= 1) return files
    val winners = LinkedHashMap<String, Pair<SplitSelectionKey, File>>()
    val order = ArrayList<Any>(files.size)
    for (file in files) {
        val key = splitSelectionKey(file)
        if (key == null) {
            order += file
            continue
        }
        val groupKey = "${key.parent}\u0000${key.family}"
        val existing = winners[groupKey]
        if (existing == null) {
            winners[groupKey] = key to file
            order += groupKey
        } else if (key.priority < existing.first.priority ||
            (key.priority == existing.first.priority && key.index < existing.first.index)
        ) {
            winners[groupKey] = key to file
        }
    }
    return order.map { slot ->
        if (slot is String) winners.getValue(slot).second else slot as File
    }
}

@Composable
internal fun BatchExtractDialog(
    vm: BrowserViewModel,
    currentDir: File,
    archives: List<File>,
    onDismiss: () -> Unit,
    onStarted: () -> Unit,
    snackbar: SnackbarHostState,
    scope: CoroutineScope
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var passwordPrompt by remember { mutableStateOf<BatchPasswordPrompt?>(null) }

    // Always render any active per-archive password prompt even after the options dialog closes.
    passwordPrompt?.let { prompt ->
        var enteredPassword by remember(prompt) { mutableStateOf("") }
        fun submit() {
            val value = enteredPassword
            passwordPrompt = null
            prompt.deferred.complete(value)
        }
        fun skip() {
            passwordPrompt = null
            prompt.deferred.complete(null)
        }
        AlertDialog(
            secureContent = true,
            onDismissRequest = ::skip,
            icon = { Icon(AppSymbols.Lock, null) },
            title = { Text(prompt.archive.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(prompt.errorRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (prompt.isWrong) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PasswordField(
                        value = enteredPassword,
                        onValueChange = { enteredPassword = it },
                        label = stringResource(R.string.word_password),
                        isError = prompt.isWrong,
                        onDone = { if (enteredPassword.isNotEmpty()) submit() }
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = enteredPassword.isNotEmpty(),
                    onClick = ::submit
                ) { Text(stringResource(R.string.action_extract)) }
            },
            dismissButton = {
                TextButton(onClick = ::skip) {
                    Text(stringResource(R.string.browser_batch_extract_skip))
                }
            }
        )
    }

    if (archives.isEmpty()) return

    val uniqueArchives = remember(archives) { dedupeSplitArchiveSelections(archives) }
    val splitGrouped = uniqueArchives.size < archives.size
    val selectionKey = remember(uniqueArchives) { uniqueArchives.joinToString("\n") { it.absolutePath } }

    var extractDest by remember(selectionKey) { mutableStateOf(ExtractDest.NEW_FOLDER) }
    var customDir by remember(selectionKey) { mutableStateOf<File?>(null) }
    var customSubfolders by remember(selectionKey) { mutableStateOf(true) }
    var password by remember(selectionKey) { mutableStateOf("") }
    var showFolderPicker by remember(selectionKey) { mutableStateOf(false) }

    val baseDir by produceState(
        initialValue = safeExtractBaseDirFast(context, uniqueArchives.first(), currentDir),
        selectionKey,
        currentDir.absolutePath
    ) {
        value = withContext(Dispatchers.IO) {
            safeExtractBaseDir(context, uniqueArchives.first(), currentDir)
        }
    }

    AlertDialog(
        secureContent = true,
        stableWidth = true,
        animateSize = false,
        onDismissRequest = onDismiss,
        icon = { Icon(AppSymbols.FolderOpen, null) },
        title = {
            Text(
                text = pluralStringResource(
                    R.plurals.browser_batch_extract_title,
                    uniqueArchives.size,
                    uniqueArchives.size
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            val pickFolder = rememberDialogChildAction(selectionKey) {
                extractDest = ExtractDest.CUSTOM
                showFolderPicker = true
            }
            val density = LocalDensity.current
            val bodyLineDp = with(density) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }
            val archiveRowDp = maxOf(bodyLineDp, 16.dp) + 16.dp + 1.dp
            val archiveListMaxHeight = archiveRowDp * 3 + 8.dp
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogScrollColumn(
                spacing = 8.dp,
                modifier = Modifier.weight(1f, fill = false)
            ) {
                Text(stringResource(R.string.browser_destination), style = MaterialTheme.typography.labelLarge)
                ExtractDestRow(
                    selected = extractDest == ExtractDest.NEW_FOLDER,
                    title = stringResource(R.string.browser_batch_extract_separate_folders),
                    subtitle = stringResource(R.string.browser_batch_extract_separate_folders_sub, baseDir.absolutePath),
                    onSelect = { extractDest = ExtractDest.NEW_FOLDER }
                )
                ExtractDestRow(
                    selected = extractDest == ExtractDest.HERE,
                    title = stringResource(R.string.browser_extract_here),
                    subtitle = baseDir.absolutePath,
                    onSelect = { extractDest = ExtractDest.HERE }
                )
                Column(verticalArrangement = Arrangement.Top) {
                    ExtractDestRow(
                        selected = extractDest == ExtractDest.CUSTOM,
                        title = stringResource(R.string.browser_choose_folder),
                        subtitle = customDir?.absolutePath ?: stringResource(R.string.browser_tap_to_pick_folder),
                        onSelect = pickFolder
                    )
                    ExtractOptionVisibility(extractDest == ExtractDest.CUSTOM, topSpacing = 8.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    customSubfolders = !customSubfolders
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = customSubfolders, onCheckedChange = { customSubfolders = it })
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.browser_batch_extract_subfolder_toggle),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                PasswordField(
                    value = password,
                    onValueChange = { password = it },
                    label = stringResource(R.string.word_password)
                )
                if (splitGrouped) {
                    Text(
                        text = stringResource(R.string.browser_batch_extract_split_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.browser_batch_extract_archives),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = uniqueArchives.size.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = archiveListMaxHeight)
                            .testTag("batch-extract-archive-list"),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        itemsIndexed(
                            items = uniqueArchives,
                            key = { _, file -> file.absolutePath }
                        ) { index, archive ->
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        AppSymbols.Archive,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = archive.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (index < uniqueArchives.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val destReady = extractDest != ExtractDest.CUSTOM || customDir != null
            Button(
                enabled = destReady,
                onClick = {
                    val chosenMode = extractDest
                    val chosenCustom = customDir
                    val chosenSubfolders = customSubfolders
                    val chosenPassword = password
                    val targetBase = baseDir
                    val appContext = context.applicationContext
                    val runnerScope = (appContext as? KArchiverApp)?.appScope ?: scope
                    val batch = uniqueArchives.toList()
                    onDismiss()
                    onStarted()
                    runBatchExtraction(
                        appContext = appContext,
                        vm = vm,
                        runnerScope = runnerScope,
                        uiScope = scope,
                        snackbar = snackbar,
                        archives = batch,
                        mode = chosenMode,
                        baseDir = targetBase,
                        customDir = chosenCustom,
                        customSubfolders = chosenSubfolders,
                        initialPassword = chosenPassword,
                        requestPassword = { archive, errRes, isWrong ->
                            if (!scope.isActive) {
                                null
                            } else {
                                val deferred = CompletableDeferred<String?>()
                                val job = scope.launch {
                                    passwordPrompt = BatchPasswordPrompt(archive, errRes, isWrong, deferred)
                                }
                                job.invokeOnCompletion { err ->
                                    if (err != null && !deferred.isCompleted) deferred.complete(null)
                                }
                                deferred.await()
                            }
                        }
                    )
                }
            ) {
                Text(stringResource(R.string.action_extract))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )

    if (showFolderPicker) {
        FolderPickerDialog(
            startDir = customDir ?: baseDir,
            vm = vm,
            onPick = {
                customDir = it
                extractDest = ExtractDest.CUSTOM
                showFolderPicker = false
            },
            onDismiss = { showFolderPicker = false }
        )
    }
}

/**
 * Runs batch extraction sequentially so BrowserViewModel's single conflict-resolution slot
 * is never overwritten. Reuses the last working password automatically and prompts per archive
 * only when a different or missing password is required.
 */
private fun runBatchExtraction(
    appContext: Context,
    vm: BrowserViewModel,
    runnerScope: CoroutineScope,
    uiScope: CoroutineScope,
    snackbar: SnackbarHostState,
    archives: List<File>,
    mode: ExtractDest,
    baseDir: File,
    customDir: File?,
    customSubfolders: Boolean,
    initialPassword: String,
    requestPassword: suspend (File, Int, Boolean) -> String?
) {
    runnerScope.launch {
        var succeeded = 0
        var failed = 0
        var passwordSkipped = 0
        var lastWorkingPassword: String? = null
        for (archive in archives) {
            val rootDir = when (mode) {
                ExtractDest.HERE, ExtractDest.NEW_FOLDER -> baseDir
                ExtractDest.CUSTOM -> customDir ?: baseDir
            }
            val useSubfolder = mode == ExtractDest.NEW_FOLDER ||
                (mode == ExtractDest.CUSTOM && customSubfolders)
            val dest = if (useSubfolder) File(rootDir, safeExtractionFolderName(archive.name)) else rootDir

            suspend fun attempt(pw: String): Result<Unit> =
                suspendCancellableCoroutine { cont ->
                    vm.startExtractTo(appContext, archive, dest, pw) { res, _ ->
                        if (cont.isActive) cont.resume(res)
                    }
                }

            var currentPw = initialPassword
            var result = attempt(currentPw)
            var pwKind = classifyPasswordError(result.exceptionOrNull())
            if (pwKind != PasswordErrorKind.NONE &&
                !lastWorkingPassword.isNullOrEmpty() &&
                lastWorkingPassword != initialPassword
            ) {
                currentPw = lastWorkingPassword
                result = attempt(currentPw)
                pwKind = classifyPasswordError(result.exceptionOrNull())
            }
            while (pwKind != PasswordErrorKind.NONE) {
                val errRes = if (pwKind == PasswordErrorKind.WRONG) {
                    R.string.browser_wrong_password
                } else {
                    R.string.browser_password_required
                }
                val entered = requestPassword(archive, errRes, pwKind == PasswordErrorKind.WRONG)
                if (entered == null) {
                    passwordSkipped++
                    failed++
                    break
                }
                currentPw = entered
                result = attempt(currentPw)
                pwKind = classifyPasswordError(result.exceptionOrNull())
            }
            if (result.isSuccess) {
                succeeded++
                if (currentPw.isNotEmpty()) {
                    lastWorkingPassword = currentPw
                }
            } else if (pwKind == PasswordErrorKind.NONE) {
                failed++
                KLog.w("BatchExtract", "Failed extracting ${archive.name}", result.exceptionOrNull())
            }
        }
        val total = archives.size
        val message = when {
            failed == 0 -> appContext.resources.getQuantityString(
                R.plurals.browser_batch_extract_done, succeeded, succeeded
            )
            succeeded == 0 -> appContext.resources.getQuantityString(R.plurals.browser_batch_extract_failed_all, total, total)
            passwordSkipped > 0 && passwordSkipped == failed -> appContext.resources.getQuantityString(
                R.plurals.browser_batch_extract_partial_pw, total, succeeded, total, passwordSkipped
            )
            else -> appContext.resources.getQuantityString(
                R.plurals.browser_batch_extract_partial, total, succeeded, total, failed
            )
        }
        uiScope.launch {
            snackbar.showSnackbar(message)
        }
    }
}
