@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.DismissibleSnackbarHost
import com.kerneldroid.karchiver.presentation.components.Icon

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.ClipData
import android.content.ClipboardManager
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import com.kerneldroid.karchiver.presentation.components.EmptyStateView
import com.kerneldroid.karchiver.presentation.components.FluidDockSlot
import com.kerneldroid.karchiver.presentation.components.KArchiverPasswordField
import com.kerneldroid.karchiver.presentation.components.horizontalEdgeFade
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.input.TextFieldState
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.isolatedArchiveInspectionEnabled
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.LocalQuoteCopyPath
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.CompressionLevels
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.archive.ArchivePassword
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import com.kerneldroid.karchiver.data.uniqueArchiveOutputName
import com.kerneldroid.karchiver.data.uniqueName
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.transferCancellation
import com.kerneldroid.karchiver.data.checkTransferActive
import com.kerneldroid.karchiver.data.compressionLevel
import com.kerneldroid.karchiver.data.defaultCompressFormatEnum
import com.kerneldroid.karchiver.data.normalizeArchiveName
import com.kerneldroid.karchiver.data.storage.SafFs
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.OwnProviderLaunchRegistry
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files

@Composable
fun ArchiveExplorerRoute(
    archive: File,
    password: ArchivePassword?,
    viewMode: ViewMode,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    elevationMode: String = "off",
    fallbackExtractDir: File? = null,
    initialListing: PreviewListing? = null,
    initialNotice: String? = null,
    sortBy: SortBy = SortBy.NAME,
    sortAscending: Boolean = true,
    foldersFirst: Boolean = true,
    onExitToFolder: (File) -> Unit = {}
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // This ViewModel belongs to one visible preview, not the browser route's
    // lifetime. Reopening the same path must not reuse a listing, selection or
    // password from an earlier incoming archive.
    val previewOwner = remember(archive) {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(previewOwner) { onDispose { previewOwner.viewModelStore.clear() } }
    val vm: ArchiveExplorerViewModel = viewModel(viewModelStoreOwner = previewOwner) {
        ArchiveExplorerViewModel(
            archive = archive,
            initialPassword = password,
            elevationMode = elevationMode,
            tempDir = context.cacheDir,
            appContext = context.applicationContext,
            initialListing = initialListing,
            initialNotice = initialNotice,
            sortBy = sortBy,
            sortAscending = sortAscending,
            foldersFirst = foldersFirst
        )
    }
    LaunchedEffect(vm, password, elevationMode) {
        vm.syncConfig(password, elevationMode)
    }
    LaunchedEffect(vm, sortBy, sortAscending, foldersFirst) {
        vm.syncSort(sortBy, sortAscending, foldersFirst)
    }
    DisposableEffect(vm) {
        onDispose { vm.cancelActiveOperation() }
    }
    val quoteCopyPath = LocalQuoteCopyPath.current
    val state by vm.state.collectAsStateWithLifecycle()
    val settingsRepo = remember(context) { SettingsRepository(context.applicationContext) }
    val settings by settingsRepo.settings.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.editNotice) {
        val raw = state.editNotice ?: return@LaunchedEffect
        vm.clearEditNotice()
        val msg = com.kerneldroid.karchiver.data.formatArchiveEditSecurityNotice(context, raw)
        if (msg != null) {
            snackbar.showSnackbar(msg)
        }
    }
    val haptics = LocalHapticFeedback.current
    val textEditorLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            vm.refresh()
        }
    }

    val isTempCacheCopy by produceState(
        initialValue = isInsideCacheDirFast(context, archive),
        archive.absolutePath
    ) {
        value = withContext(Dispatchers.IO) { isInsideCacheDir(context, archive) }
    }
    val writable = state.isWritable
    val canEdit = writable && !isTempCacheCopy && FormatRegistry.isEditableArchiveName(archive.name)
    val selectionMode = state.selected.isNotEmpty()

    var addError by remember(archive.absolutePath) { mutableStateOf<String?>(null) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    val menuKey = remember(archive, state.selected, state.insidePath, state.isLoading, canEdit) { Any() }
    var showOverflow by remember(menuKey) { mutableStateOf(false) }
    var showDestMenu by remember(menuKey) { mutableStateOf(false) }
    var showSelectionInfo by remember(menuKey) { mutableStateOf(false) }
    var destCut by remember { mutableStateOf(false) }
    var propsTarget by remember { mutableStateOf<String?>(null) }
    var pendingTreeCut by remember(archive.absolutePath) { mutableStateOf(false) }
    var pendingTreePaths by remember(archive.absolutePath) { mutableStateOf<List<String>>(emptyList()) }
    var openWithEntryPath by remember(archive.absolutePath) { mutableStateOf<String?>(null) }
    var openWithApps by remember(archive.absolutePath) { mutableStateOf<List<ResolveInfo>?>(null) }
    var compressStage by remember { mutableStateOf<File?>(null) }
    var compressRunning by remember { mutableStateOf(false) }
    var compressTaskId by remember { mutableStateOf<Long?>(null) }
    val allTasks by TaskManager.tasks.collectAsStateWithLifecycle()
    val appCleanupScope = remember(context) {
        (context.applicationContext as? com.kerneldroid.karchiver.KArchiverApp)?.appScope
    }

    fun deleteStaged(dir: File) {
        (appCleanupScope ?: scope).launch(Dispatchers.IO) {
            runCatching { deleteSingle(dir) }.onFailure { e ->
                com.kerneldroid.karchiver.data.log.KLog.w("ArchiveExplorer", "Failed to delete staged dir ${dir.absolutePath}", e)
            }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            bestEffort {
                context.cacheDir.listFiles { file ->
                    file.isDirectory && file.name.startsWith("explorer-") && file.lastModified() < cutoff
                }?.forEach { bestEffort { deleteSingle(it) } }
            }
        }
    }

    val compressTask = compressTaskId?.let { id -> allTasks.firstOrNull { it.id == id } }
    LaunchedEffect(compressTask?.status, compressTaskId) {
        val status = compressTask?.status
        if (status == TaskStatus.QUEUED || status == TaskStatus.RUNNING) {
            if (compressStage != null) compressRunning = true
        } else if (
            status == TaskStatus.DONE ||
            status == TaskStatus.FAILED ||
            status == TaskStatus.CANCELLED ||
            (compressRunning && compressTask == null && compressTaskId != null)
        ) {
            val dir = compressStage
            compressStage = null
            compressRunning = false
            compressTaskId = null
            if (dir != null) deleteStaged(dir)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val activeCompressDir = compressStage
            val activeCompressId = compressTaskId
            if (activeCompressDir != null) {
                compressStage = null
                compressRunning = false
                compressTaskId = null
                if (activeCompressId != null &&
                    TaskManager.tasks.value.firstOrNull { it.id == activeCompressId }?.isActive == true
                ) {
                    (appCleanupScope ?: scope).launch(Dispatchers.IO) {
                        bestEffort { TaskManager.await(activeCompressId) }
                        runCatching { deleteSingle(activeCompressDir) }.onFailure { e ->
                            com.kerneldroid.karchiver.data.log.KLog.w("ArchiveExplorer", "Failed to delete staged dir ${activeCompressDir.absolutePath}", e)
                        }
                    }
                } else {
                    deleteStaged(activeCompressDir)
                }
            }
        }
    }

    // Keep one explicit Back owner even at the root and during row refresh.
    // Read the current ViewModel state when Back commits, not the last frame.
    PreviewWindowBackHandler {
        if (!vm.consumePreviewBack()) onClose()
    }

    val rowsByPath = remember(state.rows) { state.rows.associateBy { it.path } }
    val selection = remember(rowsByPath, state.selected) { ArchiveSelection(rowsByPath, state.selected) }
    val items = remember(archive, state.rows) {
        state.rows.map { row ->
            val vFile = if (row.path.isEmpty()) archive else File(archive, row.path)
            FileItem(
                file = vFile,
                name = row.displayName,
                isDirectory = row.isDir,
                extension = if (row.isDir) "" else row.displayName.substringAfterLast('.', "").lowercase(),
                size = row.size,
                lastModified = row.modified
            )
        }
    }
    val virtualSelected = remember(archive, state.selected) {
        state.selected.map { path ->
            if (path.isEmpty()) archive.absolutePath else File(archive, path).absolutePath
        }.toSet()
    }
    val browserState = remember(items, virtualSelected, viewMode, state.insidePath, archive) {
        BrowserUiState(
            currentDir = if (state.insidePath.isEmpty()) archive else File(archive, state.insidePath),
            items = items,
            selected = virtualSelected,
            isSelectionMode = virtualSelected.isNotEmpty(),
            viewMode = viewMode
        )
    }

    fun entryPathOf(item: FileItem): String {
        val abs = item.file.absolutePath
        val base = archive.absolutePath
        return if (abs == base) "" else abs.removePrefix(base + "/")
    }

    fun copyEntryPaths() {
        val copied = runCatching {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(ClipData.newPlainText("paths", selection.clipboardText(quoteCopyPath)))
        }.isSuccess
        val message = if (copied) R.string.browser_paths_copied else R.string.archive_copy_failed
        scope.launch { snackbar.showSnackbar(resources.getString(message)) }
    }

    suspend fun stageSelectionToCache(tag: String, paths: List<String>): File? {
        if (paths.isEmpty()) return null
        // Only a user-requested external handoff is provider-visible. Tree copy,
        // compression and archive editing keep their separate private staging.
        var request: File? = null
        var keep = false
        try {
            withContext(Dispatchers.IO) {
                request = if (tag in setOf("open", "share", "openwith")) {
                    ShareStaging.createRequest(context.cacheDir)
                } else {
                    File(context.cacheDir, "explorer-" + tag + "-" + System.nanoTime()).also {
                        check(it.mkdir()) { "Cannot create archive staging directory" }
                    }
                }
            }
            val dir = checkNotNull(request)
            val handoff = tag == "open" || tag == "openwith" || tag == "share"
            val staged = if (handoff && isolatedArchiveInspectionEnabled()) {
                vm.stageIsolatedHandoff(paths, dir)
            } else {
                vm.extractPaths(paths, dir)
            }
            if (!staged) return null
            keep = true
            return dir
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            addError = resources.getString(R.string.archive_extract_entries_failed)
            return null
        } finally {
            if (!keep) withContext(NonCancellable + Dispatchers.IO) {
                request?.let { bestEffort { deleteSingle(it) } }
            }
        }
    }

    fun openStagedFile(file: File, entryPath: String? = null, treatAsPlainText: Boolean = false): Boolean {
        val ext = file.extension.lowercase()
        if (FormatRegistry.isArchiveFile(file.name)) {
            scope.launch {
                snackbar.showSnackbar(resources.getString(R.string.archive_nested_extract_to_open))
            }
            return false
        }
        val rawMime = FormatRegistry.forExtension(ext).mime
        val mime = if (rawMime == "application/octet-stream" && (FormatRegistry.isTextFile(file.name) || treatAsPlainText)) {
            "text/plain"
        } else {
            rawMime
        }
        val uri = try {
            safeFileProviderUri(context, file)
        } catch (_: Exception) {
            return false
        }
        if (entryPath != null) {
            val pwChars = vm.currentPasswordChars()
            try {
                OwnProviderLaunchRegistry.register(
                    uriString = uri.toString(),
                    source = TextDocumentSource.ArchiveEntry(
                        archivePath = archive.absolutePath,
                        entryPath = entryPath,
                        editable = canEdit,
                        isEncrypted = (pwChars != null) || (rowsByPath[entryPath]?.encrypted == true)
                    ),
                    passwordChars = pwChars
                )
            } finally {
                pwChars?.fill('\u0000')
            }
        } else {
            OwnProviderLaunchRegistry.register(
                uriString = uri.toString(),
                source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.SAF_READ_ONLY)
            )
        }
        val excluded = arrayOf(ComponentName(context.packageName, "com.kerneldroid.karchiver.MainActivity"))
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            val chooser = Intent.createChooser(intent, file.name).apply {
                putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded)
            }
            if (context is android.app.Activity && entryPath != null) {
                textEditorLauncher.launch(chooser)
            } else {
                context.startActivity(chooser)
            }
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            try {
                val chooser = Intent.createChooser(fallback, file.name).apply {
                    putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded)
                }
                if (context is android.app.Activity && entryPath != null) {
                    textEditorLauncher.launch(chooser)
                } else {
                    context.startActivity(chooser)
                }
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.w("ArchiveExplorer", "Failed to launch external app chooser for ${file.name}", e)
                scope.launch {
                    snackbar.showSnackbar(resources.getString(R.string.browser_cannot_open_with))
                }
                return false
            }
        }
        return true
    }

    fun openEntryFile(entryPath: String) {
        val normalizedPath = normalizeArchiveEntryPath(entryPath)
        if (normalizedPath.isEmpty()) return
        val entryName = normalizedPath.substringAfterLast('/')
        if (FormatRegistry.isArchiveFile(entryName)) {
            scope.launch {
                snackbar.showSnackbar(resources.getString(R.string.archive_nested_extract_to_open))
            }
            return
        }
        fun launchArchiveEntryInTextEditor() {
            val pwChars = vm.currentPasswordChars()
            try {
                val intent = KArchiverTextRuntime.createLaunchIntent(
                    context = context,
                    source = TextDocumentSource.ArchiveEntry(
                        archivePath = archive.absolutePath,
                        entryPath = normalizedPath,
                        editable = canEdit,
                        isEncrypted = (pwChars != null) || (rowsByPath[normalizedPath]?.encrypted == true)
                    ),
                    passwordChars = pwChars
                )
                textEditorLauncher.launch(intent)
            } finally {
                pwChars?.fill('\u0000')
            }
        }
        val useDefaultTextEditor = settings?.useKarchiverTextDefault == true
        if (FormatRegistry.isTextFile(entryName) && useDefaultTextEditor) {
            launchArchiveEntryInTextEditor()
            return
        }
        scope.launch {
            val dir = stageSelectionToCache("open", listOf(normalizedPath)) ?: return@launch
            val staged = File(dir, normalizedPath)
            if (staged.isFile) {
                val treatAsPlainText = withContext(Dispatchers.IO) {
                    FormatRegistry.isUnrecognizedFile(staged.name) && FormatRegistry.isPlainTextFileCandidate(staged)
                }
                if (treatAsPlainText && useDefaultTextEditor) {
                    withContext(Dispatchers.IO) { bestEffort { deleteSingle(dir) } }
                    launchArchiveEntryInTextEditor()
                } else {
                    if (!openStagedFile(staged, normalizedPath, treatAsPlainText = treatAsPlainText)) {
                        withContext(Dispatchers.IO) { ShareStaging.discard(context.cacheDir, staged) }
                    }
                }
            } else {
                withContext(Dispatchers.IO) { bestEffort { deleteSingle(dir) } }
            }
        }
    }

    fun shareSelection() {
        val paths = state.selected.toList()
        scope.launch {
            val dir = stageSelectionToCache("share", paths) ?: return@launch
            val files = withContext(Dispatchers.IO) {
                paths.mapNotNull { path ->
                    val rel = normalizeArchiveEntryPath(path)
                    if (rel.isEmpty()) null else File(dir, rel).takeIf { it.isFile }
                }
            }
            if (files.size != paths.size || files.isEmpty()) {
                addError = resources.getString(R.string.archive_cannot_share)
                withContext(Dispatchers.IO) { bestEffort { deleteSingle(dir) } }
                return@launch
            }
            shareFiles(context, files).onFailure {
                addError = resources.getString(R.string.archive_cannot_share)
                deleteStaged(dir)
            }
        }
    }

    // Handler discovery only needs the entry name. Write no cache copy until
    // the user has explicitly picked an external app.
    LaunchedEffect(archive.absolutePath, openWithEntryPath) {
        val path = openWithEntryPath ?: return@LaunchedEffect
        openWithApps = queryArchiveOpenWith(context, path)
    }

    fun dismissOpenWith() {
        openWithEntryPath = null
        openWithApps = null
    }

    fun pickOpenWith(app: ResolveInfo) {
        val entryPath = openWithEntryPath ?: return
        dismissOpenWith()
        if (app.isKArchiverText(context)) {
            val pwChars = vm.currentPasswordChars()
            try {
                val intent = KArchiverTextRuntime.createLaunchIntent(
                    context = context,
                    source = TextDocumentSource.ArchiveEntry(
                        archivePath = archive.absolutePath,
                        entryPath = entryPath,
                        editable = canEdit,
                        isEncrypted = (pwChars != null) || (rowsByPath[entryPath]?.encrypted == true)
                    ),
                    passwordChars = pwChars
                )
                textEditorLauncher.launch(intent)
            } finally {
                pwChars?.fill('\u0000')
            }
            return
        }
        scope.launch {
            val dir = stageSelectionToCache("openwith", listOf(entryPath)) ?: return@launch
            val target = File(dir, entryPath)
            val mime = FormatRegistry.forExtension(target.extension).mime
            if (!target.isFile || launchOpenWith(context, target, mime, app).isFailure) {
                addError = resources.getString(R.string.archive_cannot_open_with)
                deleteStaged(dir)
            }
        }
    }

    fun openWithSelection() {
        val path = state.selected.singleOrNull() ?: return
        val row = rowsByPath[path] ?: return
        if (row.isDir) return
        openWithApps = null
        openWithEntryPath = normalizeArchiveEntryPath(path).takeIf { it.isNotEmpty() }
    }

    fun extractSelectionHere(thenDelete: Boolean) {
        val paths = state.selected.toList()
        scope.launch {
            val expected = if (thenDelete) vm.transferEntries(paths) else emptyList()
            val inCache = withContext(Dispatchers.IO) { isInsideCacheDir(context, archive) }
            val baseDir = withContext(Dispatchers.IO) {
                safeExtractBaseDir(context, archive, fallbackExtractDir)
            }
            val dest = withContext(Dispatchers.IO) {
                val base = safeExtractionFolderName(archive.name)
                val taken = baseDir.list()?.toSet().orEmpty()
                val name = uniqueName(base, taken)
                File(baseDir, name).takeIf { name !in taken && it.mkdir() }
            }
            if (dest == null) {
                addError = resources.getString(R.string.archive_extract_entries_failed)
                return@launch
            }
            val ok = if (paths.isEmpty()) vm.extractAll(dest) else vm.extractPaths(paths, dest)
            if (ok) {
                withContext(Dispatchers.IO) { MediaScanHelper.scanTree(context, dest) }
                if (thenDelete && !inCache && paths.isNotEmpty()) {
                    if (withContext(Dispatchers.IO) { stagedSelectionIsComplete(dest, paths, expected) }) vm.deletePaths(paths)
                    else addError = resources.getString(R.string.archive_extract_entries_failed)
                }
            } else {
                withContext(NonCancellable + Dispatchers.IO) { if (dest.listFiles()?.isEmpty() == true) dest.delete() }
            }
        }
    }

    fun showDestMenu(cut: Boolean) {
        destCut = cut && !isTempCacheCopy
        showDestMenu = true
    }

    val addPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val destination = state.insidePath
            scope.launch {
                var failures = 0
                val staged = ArrayList<File>()
                val stageDir = File(context.cacheDir, "explorer-add-" + System.nanoTime())
                var transferred = false
                try {
                    withContext(Dispatchers.IO) {
                        if (!stageDir.mkdir()) throw IOException("Cannot create staging directory")
                        val stop = transferCancellation()
                        val resolver = context.contentResolver
                        for (uri in uris) {
                            checkTransferActive(stop)
                            var copied: File? = null
                            try {
                                val name = IncomingUriResolver.queryDisplayName(resolver, uri)
                                    ?: uri.lastPathSegment ?: ("file-" + System.nanoTime())
                                val target = uniqueChild(stageDir, name)
                                val size = IncomingUriResolver.querySize(resolver, uri)
                                val cap = IncomingUriResolver.stagingBudget(stageDir)
                                if (size != null && size > cap) throw IOException("Insufficient staging space")
                                resolver.openInputStream(uri)?.use { input ->
                                    if (!IncomingUriResolver.copyStreamWithLimit(input, target, cap, size, stop)) {
                                        throw IOException("Incomplete document")
                                    }
                                    copied = target
                                } ?: throw IOException("Cannot read file")
                                staged.add(target)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                copied?.delete()
                                failures++
                            }
                        }
                    }
                    if (staged.isNotEmpty()) {
                        transferred = true
                        vm.addFiles(staged, stagingDirToClean = stageDir, dest = destination)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    failures = uris.size
                } finally {
                    if (!transferred) withContext(NonCancellable + Dispatchers.IO) { bestEffort { deleteSingle(stageDir) } }
                }
                addError = if (failures > 0) resources.getQuantityString(R.plurals.archive_add_failed_count, failures, failures) else null
            }
        }
    }

    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            pendingTreeCut = false
            pendingTreePaths = emptyList()
            return@rememberLauncherForActivityResult
        }
        val paths = pendingTreePaths
        val cut = pendingTreeCut
        pendingTreePaths = emptyList()
        pendingTreeCut = false
        scope.launch {
            val expected = if (cut) vm.transferEntries(paths) else emptyList()
            bestEffort {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val rawDir = treeUriToPrimaryPath(uri)
            if (!cut && rawDir != null && withContext(Dispatchers.IO) { (rawDir.isDirectory || rawDir.mkdirs()) && rawDir.canWrite() }) {
                if (paths.isEmpty()) {
                    addError = resources.getString(R.string.archive_selection_changed)
                } else {
                    val ok = vm.extractPaths(paths, rawDir)
                    if (ok) {
                        withContext(Dispatchers.IO) { MediaScanHelper.scanTree(context, rawDir) }
                    }
                }
            } else {
                if (paths.isEmpty()) {
                    addError = resources.getString(R.string.archive_selection_changed)
                    return@launch
                }
                val staging = stageSelectionToCache("tree", paths) ?: return@launch
                try {
                    var failures = 0
                    val kids = withContext(Dispatchers.IO) { staging.listFiles() }
                    if (kids.isNullOrEmpty()) {
                        addError = resources.getString(R.string.archive_selection_changed)
                        return@launch
                    }
                    val complete = cut && withContext(Dispatchers.IO) {
                        stagedSelectionIsComplete(staging, paths, expected)
                    }
                    for (kid in kids) {
                        val copied = try {
                            // This picker has no overwrite confirmation.
                            SafFs.copyIn(context, uri, "", kid, replaceExisting = false, mergeDirectories = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        if (!copied) failures++
                    }
                    if (failures > 0) {
                        addError = resources.getQuantityString(R.plurals.archive_copy_to_folder_failed_count, failures, failures)
                    } else if (cut && !isTempCacheCopy) {
                        if (complete) vm.deletePaths(paths)
                        else addError = resources.getString(R.string.archive_extract_entries_failed)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { bestEffort { deleteSingle(staging) } }
                }
            }
        }
    }

    val handleItemClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        val rel = entryPathOf(item)
        val row = rowsByPath[rel]
        if (row != null && !state.isLoading) {
            when {
                selectionMode -> vm.toggleSelect(row.path)
                row.isDir -> vm.openDir(row.path)
                else -> openEntryFile(row.path)
            }
        }
    }

    val handleItemLongClick: (FileItem) -> Unit = { item ->
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val rel = entryPathOf(item)
        if (rowsByPath.containsKey(rel)) vm.toggleSelect(rel)
    }

    val microAnimations = LocalMicroAnimationsEnabled.current
    Column(modifier = modifier.fillMaxWidth()) {
        AnimatedContent(
            targetState = selectionMode,
            transitionSpec = {
                if (microAnimations) {
                    val direction = if (targetState) -1 else 1
                    (fadeIn(KArchiverMotion.fastFade) +
                        slideInVertically(KArchiverMotion.snappySpatial) { direction * (it / 5) }) togetherWith
                        (fadeOut(KArchiverMotion.fastFade) +
                            slideOutVertically(KArchiverMotion.snappySpatial) { -direction * (it / 5) })
                } else {
                    EnterTransition.None togetherWith ExitTransition.None
                }
            },
            label = "archivePreviewSelectionHeader"
        ) { selecting ->
            if (selecting) {
                val allSelected = state.rows.isNotEmpty() && state.rows.all { it.path in state.selected }
                SelectionTopBar(
                    count = state.selected.size,
                    allSelected = allSelected,
                    selectedSizeBytes = selection.bytes,
                    onClose = vm::clearSelection,
                    onSelectAll = {
                        if (allSelected) vm.clearSelection()
                        else vm.setSelection(rowsByPath.keys)
                    },
                    onInvertSelection = {
                        vm.setSelection(rowsByPath.keys.filterNotTo(LinkedHashSet()) { it in state.selected })
                    },
                    windowInsets = WindowInsets(0, 0, 0, 0)
                )
            } else {
                TopAppBar(
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = Color.Transparent
                    ),
                    title = {
                        Column {
                            Text(
                                text = archive.name,
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = pluralStringResource(R.plurals.browser_item_count, items.size, items.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(AppSymbols.Close, stringResource(R.string.action_close))
                        }
                    },
                    actions = {
                        if (canEdit) {
                            IconButton(enabled = !state.isLoading, onClick = { addPicker.launch(arrayOf("*/*")) }) {
                                Icon(AppSymbols.Add, stringResource(R.string.archive_add_files))
                            }
                        }
                    }
                )
            }
        }
        Breadcrumbs(
            current = browserState.currentDir,
            volumes = emptyList(),
            onNavigate = { f ->
                val abs = f.absolutePath
                val base = archive.absolutePath
                val rel = abs.removePrefix(base).trim('/')
                if (abs == base || abs.startsWith(base + "/")) vm.openDir(rel)
                else onExitToFolder(f)
            },
            onOpenVolumes = {}
        )
        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
        var showDelayedBusy by remember { mutableStateOf(false) }
        LaunchedEffect(state.isLoading) {
            if (state.isLoading) {
                delay(180L)
                showDelayedBusy = true
            } else {
                showDelayedBusy = false
            }
        }
        var showInitialLoader by remember { mutableStateOf(false) }
        val isEmptyLoading = state.isLoading && state.rows.isEmpty()
        LaunchedEffect(isEmptyLoading) {
            if (isEmptyLoading) {
                delay(160L)
                showInitialLoader = true
            } else {
                showInitialLoader = false
            }
        }
        val errorText = state.error?.let { stringResource(it) } ?: addError
        if (errorText != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(AppSymbols.ErrorOutline, null, Modifier.size(20.dp))
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    if (!state.isLoading && !state.listingAvailable && canRetryIsolatedPreview(state.error)) {
                        TextButton(onClick = vm::refresh) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                    IconButton(
                        onClick = { vm.dismissError(); addError = null },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(AppSymbols.Close, stringResource(R.string.archive_dismiss), Modifier.size(18.dp))
                    }
                }
            }
        }
        val readOnlyBanner: (@Composable () -> Unit)? = if (!writable && state.listingAvailable && (state.rows.isNotEmpty() || !state.isLoading)) {
            {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(AppSymbols.Lock, null, Modifier.size(20.dp))
                        Text(
                            text = stringResource(R.string.archive_preview_edit_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        } else {
            null
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            ArchiveFolderContent(insidePath = state.insidePath) {
                val listState = rememberLazyListState()
                val gridState = rememberLazyGridState()
                when {
                    state.isLoading && state.rows.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (showInitialLoader) {
                                LoadingIndicator()
                            }
                        }
                    }
                    state.rows.isEmpty() -> {
                        Column(Modifier.fillMaxSize()) {
                            if (readOnlyBanner != null) {
                                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    readOnlyBanner()
                                }
                            }
                            EmptyStateView(
                                symbol = if (state.listingAvailable) AppSymbols.FolderOpen else AppSymbols.ErrorOutline,
                                title = stringResource(
                                    if (state.listingAvailable) R.string.archive_empty_folder
                                    else R.string.archive_preview_unavailable
                                ),
                                filled = true,
                                modifier = Modifier.fillMaxWidth().weight(1f)
                            )
                        }
                    }
                    viewMode == ViewMode.LIST -> FileList(
                        state = browserState,
                        listState = listState,
                        tabletGridState = gridState,
                        onItemClick = handleItemClick,
                        onItemLongClick = handleItemLongClick,
                        onSelectionChange = { virtualPaths ->
                            val base = archive.absolutePath
                            val rels = virtualPaths.mapNotNullTo(LinkedHashSet()) { abs ->
                                if (abs == base) "" else abs.removePrefix("$base/").takeIf { it != abs }
                            }
                            vm.setSelection(rels)
                        },
                        headerContent = readOnlyBanner,
                        enableThumbnails = false
                    )
                    else -> FileGrid(
                        state = browserState,
                        gridState = gridState,
                        onItemClick = handleItemClick,
                        onItemLongClick = handleItemLongClick,
                        onSelectionChange = { virtualPaths ->
                            val base = archive.absolutePath
                            val rels = virtualPaths.mapNotNullTo(LinkedHashSet()) { abs ->
                                if (abs == base) "" else abs.removePrefix("$base/").takeIf { it != abs }
                            }
                            vm.setSelection(rels)
                        },
                        headerContent = readOnlyBanner,
                        enableThumbnails = false
                    )
                }
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = showDelayedBusy && state.rows.isNotEmpty(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                enter = if (microAnimations) {
                    fadeIn(KArchiverMotion.fastFade) +
                        slideInVertically(KArchiverMotion.snappySpatial) { -it / 2 }
                } else {
                    EnterTransition.None
                },
                exit = if (microAnimations) {
                    fadeOut(KArchiverMotion.fastFade) +
                        slideOutVertically(KArchiverMotion.snappySpatial) { -it / 2 }
                } else {
                    ExitTransition.None
                }
            ) {
                Surface(
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shadowElevation = 6.dp,
                    border = androidx.compose.foundation.BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LinearWavyProgressIndicator(Modifier.weight(1f))
                        IconButton(
                            onClick = { vm.cancelActiveOperation() },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(AppSymbols.Close, stringResource(R.string.archive_cancel), Modifier.size(18.dp))
                        }
                    }
                }
            }
            val extractDestMenu: @Composable () -> Unit = {
                DropdownMenuPopup(
                    expanded = showDestMenu,
                    onDismissRequest = { showDestMenu = false }
                ) {
                    DropdownMenuGroup(
                        shapes = MenuDefaults.groupShape(index = 0, count = 1)
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.archive_extract_here)) },
                            leadingIcon = { Icon(AppSymbols.FolderOpen, null, Modifier.size(20.dp)) },
                            onClick = {
                                showDestMenu = false
                                extractSelectionHere(destCut)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.archive_choose_folder)) },
                            leadingIcon = { Icon(AppSymbols.Folder, null, Modifier.size(20.dp)) },
                            onClick = {
                                showDestMenu = false
                                pendingTreeCut = destCut
                                pendingTreePaths = state.selected.toList()
                                treePicker.launch(null)
                            }
                        )
                    }
                }
            }
            val archiveOverflow: @Composable () -> Unit = {
                FileOverflowMenu(
                    expanded = showOverflow && selection.valid && !state.isLoading,
                    onDismiss = { showOverflow = false },
                    single = selection.single != null,
                    showProperties = selection.valid,
                    onProperties = {
                        val row = selection.single
                        if (row == null) showSelectionInfo = true else propsTarget = row.path
                    },
                    onShare = if (canEdit && selection.canShare) { { shareSelection() } } else null,
                    onOpenWith = if (selection.canOpenWith) { { openWithSelection() } } else null,
                    onCopyPath = { copyEntryPaths() },
                    copyPathLabel = stringResource(R.string.archive_copy_paths)
                )
                if (canEdit) {
                    extractDestMenu()
                }
            }
            Box(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .navigationBarsPadding()
            ) {
                if (canEdit) {
                    SelectionBottomBar(
                        visible = selection.valid && !state.isLoading,
                        canExtract = selectionMode,
                        onCopy = null,
                        onCut = { showDestMenu(true) },
                        onDelete = { showDeleteConfirm = true },
                        onCompress = { showCompressDialog = true },
                        onExtract = { showDestMenu(false) },
                        onShare = null,
                        onOpenOverflow = { showOverflow = true },
                        overflowContent = archiveOverflow
                    )
                } else {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = selection.valid && !state.isLoading,
                        enter = if (microAnimations) fadeIn(KArchiverMotion.fastFade) +
                            slideInVertically(KArchiverMotion.snappySpatial) { (it * 0.4f).toInt() } else EnterTransition.None,
                        exit = if (microAnimations) fadeOut(KArchiverMotion.fastFade) +
                            slideOutVertically(KArchiverMotion.snappySpatial) { (it * 0.35f).toInt() } else ExitTransition.None
                    ) {
                        val barContainer = MaterialTheme.colorScheme.surfaceContainerLow
                        Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = barContainer,
                                shadowElevation = 10.dp,
                                border = androidx.compose.foundation.BorderStroke(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
                                )
                            ) {
                                HorizontalFloatingToolbar(
                                    expanded = true,
                                    colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                                        toolbarContainerColor = barContainer,
                                        toolbarContentColor = MaterialTheme.colorScheme.onSurface
                                    ),
                                    expandedShadowElevation = 0.dp,
                                    collapsedShadowElevation = 0.dp,
                                    content = {
                                        FluidDockSlot(visible = selection.canShare) {
                                            IconButton(onClick = { shareSelection() }) {
                                                Icon(AppSymbols.Share, stringResource(R.string.action_share))
                                            }
                                        }
                                    },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            FilledTonalIconButton(
                                                onClick = { showDestMenu(false) },
                                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                                )
                                            ) {
                                                Icon(AppSymbols.FolderOpen, stringResource(R.string.archive_extract))
                                            }
                                            Box {
                                                IconButton(onClick = { showOverflow = true }) {
                                                    Icon(AppSymbols.MoreVert, stringResource(R.string.archive_more_actions))
                                                }
                                                archiveOverflow()
                                                extractDestMenu()
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
            DismissibleSnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
            )
        }
            }
        }
    }

    if (showDeleteConfirm) {
        val count = state.selected.size
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(resources.getQuantityString(R.plurals.archive_delete_confirm_title, count, count)) },
            text = { Text(stringResource(R.string.archive_cannot_be_undone)) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    scope.launch { vm.deleteSelected() }
                }) { Text(stringResource(R.string.archive_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.archive_cancel)) }
            }
        )
    }

    if (showCompressDialog) {
        val defaultBase = stringResource(R.string.archive_default_base)
        val initialFormat = remember(settings) { defaultCompressFormatFor(settings) }
        var format by remember { mutableStateOf(initialFormat) }
        val firstBase = remember(state.selected, defaultBase) {
            state.rows.firstOrNull { state.selected.contains(it.path) }
                ?.displayName?.substringBeforeLast('.')?.ifBlank { defaultBase } ?: defaultBase
        }
        val defaultName = remember(firstBase, initialFormat) {
            normalizeArchiveName(firstBase, initialFormat)
        }
        var name by rememberSaveable(defaultName) { mutableStateOf(defaultName) }
        val compressionPassword = remember { TextFieldState() }
        var encryptFileList by remember { mutableStateOf(true) }
        val hasPassword by remember { derivedStateOf { format.supportsPassword && compressionPassword.text.isNotEmpty() } }
        LaunchedEffect(format) {
            if (!format.supportsPassword && compressionPassword.text.isNotEmpty()) {
                compressionPassword.edit { replace(0, length, "") }
            }
        }
        LaunchedEffect(hasPassword) {
            if (!hasPassword) encryptFileList = true
        }
        val encryptHeader = format == CompressFormat.SEVEN_Z && hasPassword && encryptFileList
        val formatScroll = rememberScrollState()
        val finalName = normalizeArchiveName(name.ifBlank { defaultBase }, format)
        AlertDialog(
            secureContent = format.supportsPassword,
            stableWidth = true,
            animateSize = false,
            onDismissRequest = { showCompressDialog = false },
            icon = { Icon(AppSymbols.Archive, null) },
            title = { Text(stringResource(R.string.archive_compress_title)) },
            text = {
                DialogScrollColumn(spacing = 0.dp) {
                    // Intentional design: keep option chips in a single horizontally scrollable row
                    // with edge fade so the dialog stays vertically compact. Do not wrap with FlowRow.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalEdgeFade(formatScroll)
                            .horizontalScroll(formatScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompressFormat.entries.forEach { entry ->
                            FilterChip(
                                shapes = FilterChipDefaults.shapes(),
                                selected = format == entry,
                                onClick = {
                                    format = entry
                                    name = normalizeArchiveName(name.ifBlank { defaultBase }, entry)
                                },
                                label = { Text(entry.label) }
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.archive_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    ExtractOptionVisibility(format.supportsPassword, topSpacing = 12.dp) {
                        Column(verticalArrangement = Arrangement.Top) {
                            CompressionPasswordField(
                                state = compressionPassword,
                                label = stringResource(R.string.archive_password_optional)
                            )
                            ExtractOptionVisibility(format == CompressFormat.SEVEN_Z, topSpacing = 12.dp) {
                                EncryptFileListOption(
                                    checked = encryptHeader,
                                    enabled = hasPassword,
                                    onCheckedChange = {
                                        encryptFileList = it
                                    }
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(
                                stringResource(R.string.browser_password_aes_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    ExtractOptionVisibility(!format.supportsPassword, topSpacing = 12.dp) {
                        Text(
                            stringResource(R.string.browser_password_unsupported, format.label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.archive_will_be_created, "${archive.parentFile?.absolutePath}/$finalName"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(enabled = isArchiveOutputName(name) && isArchiveOutputName(finalName), onClick = {
                    val chosenName = finalName
                    val chosenFormat = format
                    val chosenPassword = compressionPassword.text.toString()
                    val chosenEncryptHeader = encryptHeader
                    val paths = state.selected.toList()
                    showCompressDialog = false
                    scope.launch {
                        val staging = stageSelectionToCache("compress", paths) ?: return@launch
                        var handedOff = false
                        try {
                            val files = withContext(Dispatchers.IO) {
                                staging.listFiles()?.toList()
                            } ?: emptyList()
                            if (files.isNotEmpty()) {
                                val dest = withContext(Dispatchers.IO) {
                                    val parentDir = archive.parentFile
                                    val existingNames = parentDir?.list()?.toSet().orEmpty() + archive.name
                                    val safeName = uniqueArchiveOutputName(chosenName, chosenFormat, existingNames)
                                    if (parentDir == null || safeName in existingNames) null else File(parentDir, safeName)
                                }
                                if (dest == null) {
                                    addError = resources.getString(R.string.archive_nothing_to_compress)
                                    return@launch
                                }
                                val prevDir = compressStage
                                val prevId = compressTaskId
                                if (prevDir != null) {
                                    if (prevId != null && TaskManager.tasks.value.firstOrNull { it.id == prevId }?.isActive == true) {
                                        (appCleanupScope ?: scope).launch(Dispatchers.IO) {
                                            bestEffort { TaskManager.await(prevId) }
                                            runCatching { deleteSingle(prevDir) }.onFailure { e ->
                                                com.kerneldroid.karchiver.data.log.KLog.w("ArchiveExplorer", "Failed to delete staged dir ${prevDir.absolutePath}", e)
                                            }
                                        }
                                    } else {
                                        deleteStaged(prevDir)
                                    }
                                }
                                val effectivePassword = if (chosenFormat.supportsPassword) chosenPassword.ifEmpty { null } else null
                                val startedId = runCatching {
                                    TaskManager.startCompress(
                                        context,
                                        files,
                                        dest,
                                        chosenFormat,
                                        effectivePassword,
                                        elevationMode,
                                        level = compressionLevelFor(settings, chosenFormat),
                                        encryptHeader = chosenEncryptHeader
                                    )
                                }
                                startedId.onSuccess { taskId ->
                                    compressTaskId = taskId
                                    compressStage = staging
                                    compressRunning = true
                                    handedOff = true
                                }.onFailure { err ->
                                    addError = err.message ?: resources.getString(R.string.archive_nothing_to_compress)
                                }
                            } else {
                                addError = resources.getString(R.string.archive_nothing_to_compress)
                            }
                        } finally {
                            if (!handedOff) withContext(NonCancellable + Dispatchers.IO) { bestEffort { deleteSingle(staging) } }
                        }
                        if (handedOff) vm.clearSelection()
                    }
                }) { Text(stringResource(R.string.archive_compress_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showCompressDialog = false }) { Text(stringResource(R.string.archive_cancel)) }
            }
        )
    }

    state.passwordPromptError?.let { promptErr ->
        var retryPassword by remember(promptErr) { mutableStateOf("") }
        val isWrong = promptErr == R.string.browser_wrong_password
        AlertDialog(
            secureContent = true,
            onDismissRequest = vm::dismissPasswordPrompt,
            icon = { Icon(AppSymbols.Lock, null) },
            title = { Text(archive.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(promptErr),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isWrong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    KArchiverPasswordField(
                        value = retryPassword,
                        onValueChange = { retryPassword = it },
                        label = stringResource(R.string.word_password),
                        isError = isWrong,
                        onDone = {
                            if (retryPassword.isNotEmpty()) {
                                val entered = retryPassword
                                retryPassword = ""
                                vm.submitPassword(entered)
                            }
                        }
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = retryPassword.isNotEmpty(),
                    onClick = {
                        val entered = retryPassword
                        retryPassword = ""
                        vm.submitPassword(entered)
                    }
                ) { Text(stringResource(R.string.browser_unlock)) }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissPasswordPrompt) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showSelectionInfo && selection.valid) {
        AlertDialog(
            onDismissRequest = { showSelectionInfo = false },
            title = { Text(stringResource(R.string.action_properties)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(archive.name, maxLines = 2)
                    Text(stringResource(R.string.browser_pull_counts,
                        pluralStringResource(R.plurals.browser_pull_folders, selection.folders, selection.folders),
                        pluralStringResource(R.plurals.browser_pull_files, selection.files, selection.files)))
                    Text(formatBytes(selection.bytes))
                }
            },
            confirmButton = {
                TextButton(onClick = { showSelectionInfo = false }) { Text(stringResource(R.string.action_close)) }
            }
        )
    }

    propsTarget?.let { target ->
        val entry = rowsByPath[target]
        val targetProps = remember(target, entry, canEdit) {
            val base = ArchiveEntryPropertiesTarget(
                vm = vm,
                path = target,
                displayName = entry?.displayName ?: target.trimEnd('/').substringAfterLast('/'),
                isDir = entry?.isDir ?: false,
                size = entry?.size ?: 0L,
                modified = entry?.modified ?: 0L,
                mode = entry?.mode ?: 0,
                writable = canEdit,
                metadataEditable = canEdit && supportsEntryMetadata(archive),
                scope = scope
            )
            object : PropertiesTarget by base {
                override val canSetModified: Boolean get() = canEdit && supportsEntryDate(archive)
                override val canChmod: Boolean get() = canEdit && supportsEntryMode(archive)
            }
        }
        PropertiesSheet(target = targetProps, onDismiss = { propsTarget = null })
    }

    val resolvedOpenWithApps = openWithApps
    if (openWithEntryPath != null && resolvedOpenWithApps != null) {
        OpenWithDialog(
            apps = resolvedOpenWithApps,
            packageManager = context.packageManager,
            onDismiss = { dismissOpenWith() },
            onPick = { app -> pickOpenWith(app) }
        )
    }
}

private fun supportsEntryMetadata(archive: File): Boolean =
    supportsEntryDate(archive) || supportsEntryMode(archive)

private fun supportsEntryDate(archive: File): Boolean {
    val name = archive.name.lowercase()
    if (name.endsWith(".7z")) return true
    return supportsEntryMode(archive)
}

private fun supportsEntryMode(archive: File): Boolean {
    val name = archive.name.lowercase()
    if (name.endsWith(".zip") || name.endsWith(".cbz")) return true
    val tarSuffixes = listOf(
        ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tbz",
        ".tar.xz", ".txz", ".tar.zst", ".tzst", ".tar.lz4", ".tlz4"
    )
    return tarSuffixes.any { name.endsWith(it) }
}

internal fun uniqueChild(dir: File, name: String): File {
    val leaf = name.replace('\\', '/').substringAfterLast('/').takeIf(::isArchiveOutputName) ?: "file"
    val clean = IncomingUriResolver.sanitizeIncomingFileName(leaf)
    val candidate = File(dir, clean)
    if (!candidate.exists()) return candidate
    val taken = dir.list()?.toSet() ?: throw IOException("Cannot list staging folder")
    return File(dir, uniqueName(clean, taken))
}

internal fun stagedSelectionIsComplete(root: File, paths: List<String>, expected: List<PreviewEntry>): Boolean {
    if (paths.isEmpty() || expected.isEmpty()) return false
    fun resolve(name: String): File? {
        val clean = normalizeArchiveEntryPath(name)
        if (clean.isEmpty()) return null
        var current = root
        for (part in clean.split('/')) {
            current = File(current, part)
            if (Files.isSymbolicLink(current.toPath())) return null
        }
        return current
    }
    if (paths.any { resolve(it)?.exists() != true }) return false
    val seen = HashSet<String>()
    return expected.all { entry ->
        val name = normalizeArchiveEntryPath(entry.name)
        val target = resolve(name) ?: return@all false
        seen.add(name) && if (entry.isDir || entry.name.endsWith('/')) target.isDirectory
        else target.isFile && target.length() == entry.size
    }
}

private fun compressionLevelFor(settings: AppSettings?, format: CompressFormat): Int {
    if (settings == null) return -1
    if (CompressionLevels.spec(format) == null) return -1
    return CompressionLevels.clamp(format, settings.compressionLevel(format))
}

private fun defaultCompressFormatFor(settings: AppSettings?): CompressFormat =
    settings?.defaultCompressFormatEnum() ?: CompressFormat.ZIP

private fun treeUriToPrimaryPath(uri: Uri): File? {
    return try {
        val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
        if (uri.authority != "com.android.externalstorage.documents") return null
        val parts = docId.split(":", limit = 2)
        if (parts.size < 2 || !parts[0].equals("primary", ignoreCase = true)) return null
        val relative = parts[1]
        if (relative.startsWith('/') || relative.split('/').any { it == ".." } || '\u0000' in relative) return null
        File(Environment.getExternalStorageDirectory(), relative)
    } catch (_: Exception) {
        null
    }
}

private class LastPreviewFolder(var path: String)

/**
 * Animate the incoming folder, not both trees: never retain stale file rows as
 * clickable or accessible while the next folder is already active.
 */
@Composable
private fun ArchiveFolderContent(insidePath: String, content: @Composable () -> Unit) {
    val lastFolder = remember { LastPreviewFolder(insidePath) }
    val travel = remember(insidePath) { archiveFolderTravel(lastFolder.path, insidePath) }
    SideEffect { lastFolder.path = insidePath }
    val shouldAnimate = LocalMicroAnimationsEnabled.current && travel != ArchiveFolderTravel.NONE
    val end = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val direction = if (travel == ArchiveFolderTravel.BACK) -end else end
    key(insidePath) {
        val visibility = remember {
            MutableTransitionState(initialState = !shouldAnimate).apply { targetState = true }
        }
        AnimatedVisibility(
            visibleState = visibility,
            modifier = Modifier.fillMaxSize().clipToBounds(),
            enter = if (shouldAnimate) {
                fadeIn(KArchiverMotion.fastFade) +
                    slideInHorizontally(KArchiverMotion.snappySpatial) { direction * (it / 12) }
            } else EnterTransition.None,
            exit = ExitTransition.None,
            label = "archivePreviewFolder"
        ) { content() }
    }
}
