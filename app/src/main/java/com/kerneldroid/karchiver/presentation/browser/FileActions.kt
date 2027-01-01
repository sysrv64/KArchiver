package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.SymbolIcon

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.content.pm.ResolveInfo
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogWindowMotionEffect
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import com.kerneldroid.karchiver.presentation.components.StableNameSupportingText
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonSize
import androidx.compose.material3.Surface
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.isInputValid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.canStageForExternal
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import com.kerneldroid.karchiver.presentation.components.AdaptiveActionSurface
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.isOwnAppExternalDataPath
import com.kerneldroid.karchiver.data.ChecksumCalculator
import com.kerneldroid.karchiver.data.FileChecksums
import com.kerneldroid.karchiver.data.FileProperties
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.FormatRegistry
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.data.formatBytes
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
enum class FavoriteSelectionState { NONE, ALL, MIXED }

@Composable
fun FileOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    single: Boolean,
    favoriteState: FavoriteSelectionState? = null,
    onAddFavorites: (() -> Unit)? = null,
    onRemoveFavorites: (() -> Unit)? = null,
    onInvertFavorites: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    onBatchRename: (() -> Unit)? = null,
    onProperties: () -> Unit,
    onShare: (() -> Unit)? = null,
    onOpenWith: (() -> Unit)?,
    onCopyPath: (() -> Unit)? = null,
    copyPathLabel: String? = null,
    showProperties: Boolean = single,
    onInspectMoltSfx: (() -> Unit)? = null,
) {
    var showFavSubmenu by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded) showFavSubmenu = false
    }
    val hasFavActions = favoriteState != null && onAddFavorites != null && onRemoveFavorites != null
    val showTopGroup = showProperties || (single && onRename != null) ||
        (!single && onBatchRename != null) || hasFavActions
    val showBottomGroup = onShare != null || (single && onOpenWith != null) || onCopyPath != null ||
        (single && onInspectMoltSfx != null)
    DropdownMenuPopup(
        expanded = expanded && !showFavSubmenu,
        onDismissRequest = onDismiss
    ) {
        if (showTopGroup) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = if (showBottomGroup) 2 else 1)
            ) {
                if (single && onRename != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_rename)) },
                        trailingIcon = { Icon(AppSymbols.Edit, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onRename() }
                    )
                }
                if (!single && onBatchRename != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_batch_rename)) },
                        trailingIcon = { Icon(AppSymbols.Edit, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onBatchRename() }
                    )
                }
                if (showProperties) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_properties)) },
                        trailingIcon = { Icon(AppSymbols.Info, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onProperties() }
                    )
                }
                if (hasFavActions) {
                    when (favoriteState) {
                        FavoriteSelectionState.NONE -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_add_favorite)) },
                            trailingIcon = {
                                SymbolIcon(
                                    symbol = AppSymbols.Star,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    filled = false
                                )
                            },
                            onClick = { onDismiss(); onAddFavorites.invoke() }
                        )
                        FavoriteSelectionState.ALL -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_remove_favorite)) },
                            trailingIcon = {
                                SymbolIcon(
                                    symbol = AppSymbols.Star,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                    filled = true
                                )
                            },
                            onClick = { onDismiss(); onRemoveFavorites.invoke() }
                        )
                        FavoriteSelectionState.MIXED -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_favorites_menu)) },
                            leadingIcon = {
                                SymbolIcon(
                                    symbol = AppSymbols.Star,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                    filled = true
                                )
                            },
                            trailingIcon = { Icon(AppSymbols.ChevronRight, null, Modifier.size(20.dp)) },
                            onClick = { showFavSubmenu = true }
                        )
                    }
                }
            }
        }
        if (showBottomGroup) {
            if (showTopGroup) Spacer(Modifier.height(3.dp))
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(
                    index = if (showTopGroup) 1 else 0,
                    count = if (showTopGroup) 2 else 1
                )
            ) {
                if (onShare != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_share)) },
                        trailingIcon = { Icon(AppSymbols.Share, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onShare() }
                    )
                }
                if (single && onOpenWith != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_open_with)) },
                        trailingIcon = { Icon(AppSymbols.OpenInNew, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onOpenWith() }
                    )
                }
                if (single && onInspectMoltSfx != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.low_space_zip_inspect_sfx)) },
                        trailingIcon = { Icon(AppSymbols.FolderZip, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onInspectMoltSfx() }
                    )
                }
                if (onCopyPath != null) {
                    DropdownMenuItem(
                        text = { Text(copyPathLabel ?: stringResource(R.string.browser_copy_path)) },
                        trailingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                        onClick = { onDismiss(); onCopyPath() }
                    )
                }
            }
        }
    }
    if (hasFavActions && favoriteState == FavoriteSelectionState.MIXED) {
        DropdownMenuPopup(
            expanded = expanded && showFavSubmenu,
            onDismissRequest = {
                showFavSubmenu = false
                onDismiss()
            }
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = 1)
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_favorites_add_remaining)) },
                    trailingIcon = {
                        SymbolIcon(
                            symbol = AppSymbols.Star,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                            filled = true
                        )
                    },
                    onClick = {
                        showFavSubmenu = false
                        onDismiss()
                        onAddFavorites.invoke()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_favorites_remove_selected)) },
                    trailingIcon = {
                        SymbolIcon(
                            symbol = AppSymbols.Star,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            filled = false
                        )
                    },
                    onClick = {
                        showFavSubmenu = false
                        onDismiss()
                        onRemoveFavorites.invoke()
                    }
                )
                if (onInvertFavorites != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_favorites_invert)) },
                        trailingIcon = { Icon(AppSymbols.Refresh, null, Modifier.size(20.dp)) },
                        onClick = {
                            showFavSubmenu = false
                            onDismiss()
                            onInvertFavorites()
                        }
                    )
                }
            }
        }
    }
}

private fun octalToSymbolic(mode: Int): String {
    val bits = listOf(0x100 to 'r', 0x80 to 'w', 0x40 to 'x', 0x20 to 'r', 0x10 to 'w', 0x8 to 'x', 0x4 to 'r', 0x2 to 'w', 0x1 to 'x')
    return bits.joinToString("") { (mask, c) -> if (mode and mask != 0) c.toString() else "-" }
}

internal fun initialRenameSelection(name: String, isDirectory: Boolean): TextRange {
    if (isDirectory || name.isEmpty()) return TextRange(0, name.length)
    val dot = name.lastIndexOf('.')
    return if (dot > 0) TextRange(0, dot) else TextRange(0, name.length)
}

internal fun isInsideCacheDir(cacheDir: File, file: File): Boolean = runCatching {
    val cacheCanonical = cacheDir.canonicalPath.trimEnd(File.separatorChar)
    val fileCanonical = file.canonicalPath
    fileCanonical == cacheCanonical || fileCanonical.startsWith(cacheCanonical + File.separator)
}.getOrElse {
    val cacheAbs = cacheDir.absolutePath.trimEnd(File.separatorChar)
    val fileAbs = file.absolutePath
    fileAbs == cacheAbs || fileAbs.startsWith(cacheAbs + File.separator)
}

internal fun isInsideCacheDir(context: Context, file: File): Boolean =
    isInsideCacheDir(context.cacheDir, file)

internal fun isInsideCacheDirFast(context: Context, file: File): Boolean {
    val cacheAbs = context.cacheDir.absolutePath.trimEnd(File.separatorChar)
    val fileAbs = file.absolutePath
    return fileAbs == cacheAbs || fileAbs.startsWith(cacheAbs + File.separator)
}

internal fun safeExtractBaseDir(context: Context, archiveFile: File, currentDir: File? = null): File {
    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (!isInsideCacheDir(context, archiveFile)) {
        val parent = archiveFile.parentFile
        if (parent != null && !isInsideCacheDir(context, parent)) {
            return parent
        }
    }
    if (currentDir != null && currentDir.isDirectory && !isInsideCacheDir(context, currentDir)) {
        return currentDir
    }
    return downloads
}

internal fun safeExtractBaseDirFast(context: Context, archiveFile: File, currentDir: File? = null): File {
    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (!isInsideCacheDirFast(context, archiveFile)) {
        val parent = archiveFile.parentFile
        if (parent != null && !isInsideCacheDirFast(context, parent)) {
            return parent
        }
    }
    if (currentDir != null && !isInsideCacheDirFast(context, currentDir)) {
        return currentDir
    }
    return downloads
}

interface PropertiesTarget {
    val title: String
    val canRename: Boolean get() = false
    val canSetModified: Boolean get() = false
    val canChmod: Boolean get() = false
    val checksumFile: File? get() = null
    suspend fun load(): FileProperties
    fun rename(newName: String, onDone: (Result<Unit>) -> Unit) = onDone(Result.failure(UnsupportedOperationException()))
    fun setModified(millis: Long, onDone: (Result<Unit>) -> Unit) = onDone(Result.failure(UnsupportedOperationException()))
    fun chmod(mode: Int, onDone: (Result<Unit>) -> Unit) = onDone(Result.failure(UnsupportedOperationException()))
}

class FilePropertiesTarget(
    private val file: File,
    private val repo: FileSystemRepository,
    private val elevated: Boolean,
    private val onRenameRequest: (String, (Result<Unit>) -> Unit) -> Unit,
    private val onSetModifiedRequest: (Long, (Result<Unit>) -> Unit) -> Unit,
    private val onChmodRequest: (Int, (Result<Unit>) -> Unit) -> Unit,
    private val elevatedFs: com.kerneldroid.karchiver.data.elevation.ElevatedFS? = null
) : PropertiesTarget {
    override val title: String get() = file.name
    override val canRename: Boolean get() = true
    override val canSetModified: Boolean get() = true
    override val canChmod: Boolean get() = true
    override val checksumFile: File? get() = file.takeIf { it.isFile }
    override suspend fun load(): FileProperties = repo.loadProperties(file, elevated, elevatedFs)
    override fun rename(newName: String, onDone: (Result<Unit>) -> Unit) =
        onRenameRequest(newName) { r -> onDone(r.map { }) }
    override fun setModified(millis: Long, onDone: (Result<Unit>) -> Unit) =
        onSetModifiedRequest(millis, onDone)
    override fun chmod(mode: Int, onDone: (Result<Unit>) -> Unit) =
        onChmodRequest(mode, onDone)
}

class ArchiveEntryPropertiesTarget(
    private val vm: ArchiveExplorerViewModel,
    private val path: String,
    private val displayName: String,
    private val isDir: Boolean,
    private val size: Long,
    private val modified: Long,
    private val mode: Int,
    private val writable: Boolean,
    private val metadataEditable: Boolean,
    private val scope: CoroutineScope
) : PropertiesTarget {
    private var currentModified: Long = modified
    private var currentMode: Int? = mode.takeIf { it > 0 }

    override val title: String get() = displayName
    override val canRename: Boolean get() = writable
    override val canSetModified: Boolean get() = metadataEditable
    override val canChmod: Boolean get() = metadataEditable

    override suspend fun load(): FileProperties = withContext(Dispatchers.IO) {
        FileProperties(
            name = displayName,
            path = "/" + path.trimStart('/'),
            isDir = isDir,
            sizeBytes = if (isDir) null else size,
            modified = currentModified,
            mime = if (isDir) "inode/directory"
            else FormatRegistry.forExtension(displayName.substringAfterLast('.', "")).mime,
            modeSymbolic = currentMode?.let(::octalToSymbolic),
            modeOctal = currentMode,
            canModify = writable,
            elevated = false
        )
    }

    override fun rename(newName: String, onDone: (Result<Unit>) -> Unit) {
        scope.launch {
            val ok = vm.renameEntry(path, newName)
            val detail = vm.consumeLastErrorDetail()
            onDone(
                if (ok) Result.success(Unit)
                else Result.failure(
                    if (detail == "The file name did not change after the operation") {
                        com.kerneldroid.karchiver.data.MutationNotAppliedException(detail)
                    } else {
                        Exception(detail ?: "Could not rename")
                    }
                )
            )
        }
    }

    override fun setModified(millis: Long, onDone: (Result<Unit>) -> Unit) {
        scope.launch {
            val ok = vm.setEntryModified(path, millis)
            val detail = vm.consumeLastErrorDetail()
            if (ok) currentModified = millis
            onDone(
                if (ok) Result.success(Unit)
                else Result.failure(
                    if (detail == "The storage accepted the request, but the value did not change") {
                        com.kerneldroid.karchiver.data.MutationNotAppliedException(detail)
                    } else {
                        Exception(detail ?: "Could not change date")
                    }
                )
            )
        }
    }

    override fun chmod(mode: Int, onDone: (Result<Unit>) -> Unit) {
        scope.launch {
            val ok = vm.setEntryMode(path, mode)
            val detail = vm.consumeLastErrorDetail()
            if (ok) currentMode = mode
            onDone(
                if (ok) Result.success(Unit)
                else Result.failure(
                    if (detail == "The storage accepted the request, but the value did not change") {
                        com.kerneldroid.karchiver.data.MutationNotAppliedException(detail)
                    } else {
                        Exception(detail ?: "Could not set permissions")
                    }
                )
            )
        }
    }
}

internal fun formatMutationFailure(
    context: Context,
    @androidx.annotation.StringRes fallbackRes: Int,
    error: Throwable?,
    isRename: Boolean = false
): String {
    if (error is com.kerneldroid.karchiver.data.lowspace.MoltMutationDenied) {
        return context.getString(com.kerneldroid.karchiver.data.archive.moltMutationMessageRes(error))
    }
    if (error is java.nio.file.FileAlreadyExistsException) {
        return context.getString(R.string.browser_name_already_exists)
    }
    if (error is com.kerneldroid.karchiver.data.MutationNotAppliedException) {
        return context.getString(
            if (isRename) R.string.browser_rename_not_verified else R.string.browser_change_not_verified
        )
    }
    val detail = error?.message?.trim().orEmpty()
    val generic = setOf(
        "Could not rename",
        "Could not change date",
        "Could not set permissions",
        "Cannot change date here",
        "Rename failed"
    )
    return if (detail.isNotEmpty() && detail !in generic) {
        context.getString(R.string.browser_change_not_applied, detail)
    } else {
        context.getString(fallbackRes)
    }
}

@Composable
private fun PropertiesField(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = if (LocalMicroAnimationsEnabled.current) {
            expandVertically(animationSpec = tween(160), expandFrom = Alignment.Top) +
                fadeIn(animationSpec = tween(120))
        } else {
            expandVertically(animationSpec = snap(), expandFrom = Alignment.Top) + fadeIn(animationSpec = snap())
        },
        exit = if (LocalMicroAnimationsEnabled.current) {
            shrinkVertically(animationSpec = tween(120), shrinkTowards = Alignment.Top) +
                fadeOut(animationSpec = tween(90))
        } else {
            shrinkVertically(animationSpec = snap(), shrinkTowards = Alignment.Top) + fadeOut(animationSpec = snap())
        },
    ) {
        content()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PropertiesSheet(
    target: PropertiesTarget,
    onDismiss: () -> Unit
) {
    var props by remember(target) { mutableStateOf<FileProperties?>(null) }
    var loaded by remember(target) { mutableStateOf(false) }
    var editMode by remember(target) { mutableStateOf(false) }
    var octalText by remember(target) { mutableStateOf("") }
    var reloadTick by remember(target) { mutableIntStateOf(0) }
    var showRename by remember(target) { mutableStateOf(false) }
    var showDatePicker by remember(target) { mutableStateOf(false) }
    var selectedDate by remember(target) { mutableStateOf<Long?>(null) }
    var savingMetadata by remember(target) { mutableStateOf(false) }
    var checksums by remember(target) { mutableStateOf<FileChecksums?>(null) }
    var checksumComputing by remember(target) { mutableStateOf(false) }
    var checksumProgress by remember(target) { mutableStateOf<Float?>(null) }
    var checksumError by remember(target) { mutableStateOf(false) }
    var compareOpen by remember(target) { mutableStateOf(false) }
    var permissionsFocused by remember(target) { mutableStateOf(false) }
    var compareFocused by remember(target) { mutableStateOf(false) }
    var compareHash by remember(target) { mutableStateOf("") }
    var copiedLabel by remember(target) { mutableStateOf<String?>(null) }
    val checksumScope = rememberCoroutineScope()
    val sheetSnackbarHostState = remember(target) { SnackbarHostState() }
    val context = LocalContext.current
    val resources = LocalResources.current
    LaunchedEffect(target, reloadTick) {
        props = withContext(Dispatchers.IO) { runCatching { target.load() }.getOrNull() }
        loaded = true
    }
    if (!loaded) return
    val isDialogPresentation = com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo().isMediumOrExpanded
    AdaptiveActionSurface(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        contentHandlesInsets = true
    ) {
        val openRename = rememberDialogChildAction(target) { showRename = true }
        val openDatePicker = rememberDialogChildAction(target) { showDatePicker = true }
        val childDialogVisible = showRename || showDatePicker || selectedDate != null
        // Only the parent's own focused editor may consume its IME insets.
        // A child closing with a still-animating keyboard must not move the sheet.
        val parentEditorFocused = editMode && permissionsFocused || compareOpen && compareFocused
        Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (!childDialogVisible && parentEditorFocused && !isDialogPresentation) Modifier.imePadding() else Modifier)
                .verticalScroll(rememberScrollState())
                .then(if (isDialogPresentation) Modifier else Modifier.navigationBarsPadding())
                .padding(horizontal = 20.dp)
                .padding(bottom = if (isDialogPresentation) 8.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(stringResource(R.string.action_properties), style = MaterialTheme.typography.titleLarge)
            val p = props
            if (p == null) {
                Text(stringResource(R.string.word_loading), style = MaterialTheme.typography.bodyMedium)
                return@Column
            }
            val canRename = p.canModify && target.canRename
            val canSetDate = p.canModify && target.canSetModified && !savingMetadata
            val canEditMode = p.canEditPermissions && target.canChmod
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.word_name), style = MaterialTheme.typography.titleSmall)
                    Text(
                        p.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (canRename) {
                    IconButton(onClick = openRename) {
                        Icon(AppSymbols.Edit, stringResource(R.string.action_rename))
                    }
                }
            }
            PropRow(stringResource(R.string.browser_path), p.path)
            PropRow(
                stringResource(R.string.word_size),
                p.sizeBytes?.let {
                    val formatted = formatBytes(it)
                    if (p.sizePartial) stringResource(R.string.browser_pull_size_at_least, formatted)
                    else formatted
                } ?: stringResource(R.string.browser_unknown)
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.then(
                    if (canSetDate) Modifier.clickable(onClick = openDatePicker) else Modifier
                )
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.browser_modified), style = MaterialTheme.typography.titleSmall)
                    Text(
                        SimpleDateFormat("d MMM yyyy, HH:mm", LocalConfiguration.current.locales[0]).format(Date(p.modified)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (canSetDate) {
                    IconButton(onClick = openDatePicker) {
                        Icon(
                            AppSymbols.CalendarMonth,
                            stringResource(R.string.browser_modified),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            PropRow(stringResource(R.string.word_type), p.mime)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.word_permissions), style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (p.modeSymbolic != null && p.modeOctal != null) "${p.modeSymbolic} (${p.modeOctal.toString(8).padStart(3, '0')})"
                        else stringResource(R.string.browser_unavailable),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        stringResource(
                            if (p.permissionsManagedByAndroid) R.string.browser_permissions_managed_by_android
                            else if (canEditMode && p.elevated) R.string.browser_elevated_access_note
                            else if (canEditMode) R.string.browser_permissions_editable
                            else R.string.browser_read_only_location
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (canEditMode) {
                    IconButton(enabled = !savingMetadata, onClick = {
                        octalText = p.modeOctal?.toString(8)?.padStart(3, '0').orEmpty()
                        editMode = !editMode
                    }) { Icon(AppSymbols.Edit, stringResource(R.string.browser_edit_permissions)) }
                }
            }
            PropertiesField(visible = editMode && canEditMode) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val parsed = octalText.toIntOrNull(8)?.takeIf { it in 0..0x1FF }
                    OutlinedTextField(
                        value = octalText,
                        onValueChange = { v ->
                            if (v.length <= 3 && v.all { it in '0'..'7' }) octalText = v
                        },
                        label = { Text(stringResource(R.string.browser_octal_mode)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        supportingText = {
                            Text(parsed?.let { octalToSymbolic(it) } ?: stringResource(R.string.browser_three_octal_digits))
                        },
                        modifier = Modifier.fillMaxWidth().onFocusChanged { permissionsFocused = it.hasFocus }
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        TextButton(onClick = { editMode = false }) { Text(stringResource(R.string.action_cancel)) }
                        TextButton(
                            enabled = parsed != null && !savingMetadata,
                            onClick = {
                                val mode = parsed
                                if (mode != null) {
                                    savingMetadata = true
                                    target.chmod(mode) { result ->
                                        savingMetadata = false
                                        if (result.isSuccess) {
                                            editMode = false
                                            reloadTick++
                                        }
                                        checksumScope.launch {
                                            sheetSnackbarHostState.showSnackbar(
                                                if (result.isSuccess) resources.getString(R.string.browser_permissions_updated)
                                                else formatMutationFailure(
                                                    context,
                                                    R.string.browser_could_not_set_permissions,
                                                    result.exceptionOrNull()
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        ) { Text(stringResource(R.string.browser_apply)) }
                    }
                }
            }
            val fileForChecksum = target.checksumFile
            if (fileForChecksum != null) {
                HorizontalDivider()
                Text(stringResource(R.string.browser_checksums_title), style = MaterialTheme.typography.titleSmall)
                when {
                    checksumComputing -> {
                        val progress = checksumProgress
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "${stringResource(R.string.browser_checksums_calculating)} (${(progress * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                stringResource(R.string.browser_checksums_calculating),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    checksums == null -> {
                        if (checksumError) {
                            Text(
                                stringResource(R.string.browser_checksums_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                checksumComputing = true
                                checksumProgress = null
                                checksumError = false
                                checksumScope.launch {
                                    var lastReportedAt = 0L
                                    val res = runCatching {
                                        ChecksumCalculator.compute(fileForChecksum) { bytesRead, totalBytes ->
                                            if (totalBytes > 0L) {
                                                val now = android.os.SystemClock.uptimeMillis()
                                                if (bytesRead >= totalBytes || now - lastReportedAt >= 50L) {
                                                    lastReportedAt = now
                                                    val fraction = (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                                    checksumScope.launch(Dispatchers.Main.immediate) {
                                                        checksumProgress = fraction
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    checksumComputing = false
                                    checksumProgress = null
                                    res.fold(
                                        onSuccess = { checksums = it },
                                        onFailure = { checksumError = true }
                                    )
                                }
                            }
                        ) {
                            Text(stringResource(R.string.browser_checksums_calculate))
                        }
                    }
                    else -> {
                        val cs = checksums ?: return@Column
                        val hashEntries = remember(cs) {
                            listOf(
                                "MD5" to cs.md5,
                                "SHA-1" to cs.sha1,
                                "SHA-256" to cs.sha256
                            )
                        }
                        val pagerState = rememberPagerState(pageCount = { hashEntries.size })
                        fun copyHash(label: String, value: String) {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
                            copiedLabel = label
                        }
                        val pageAnimation = remember { tween<Float>(durationMillis = 240) }
                        ButtonGroup(
                            overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
                            expandedRatio = 0f,
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        ) {
                            hashEntries.forEachIndexed { index, (label, _) ->
                                val selectPage: () -> Unit = {
                                    checksumScope.launch {
                                        pagerState.animateScrollToPage(index, animationSpec = pageAnimation)
                                    }
                                }
                                customItem(
                                    buttonGroupContent = {
                                        val shapes = when (index) {
                                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                            hashEntries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                        }
                                        ToggleButton(
                                            checked = pagerState.currentPage == index,
                                            onCheckedChange = { selectPage() },
                                            buttonSize = ToggleButtonSize.ExtraSmall,
                                            shapes = shapes,
                                        ) {
                                            Text(label, maxLines = 1)
                                        }
                                    },
                                    menuContent = { menuState ->
                                        DropdownMenuItem(
                                            text = { Text(label) },
                                            onClick = {
                                                menuState.dismiss()
                                                selectPage()
                                            },
                                        )
                                    },
                                )
                            }
                        }
                        HorizontalPager(
                            state = pagerState,
                            beyondViewportPageCount = 0,
                            pageSpacing = 8.dp,
                            verticalAlignment = Alignment.Top,
                            flingBehavior = PagerDefaults.flingBehavior(pagerState, snapAnimationSpec = pageAnimation),
                            overscrollEffect = null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clipToBounds()
                                .animateContentSize(animationSpec = KArchiverMotion.snappySize)
                        ) { page ->
                            val (label, hash) = hashEntries[page]
                            ChecksumRow(
                                label = label,
                                hash = hash,
                                copied = copiedLabel == label,
                                onClick = { copyHash(label, hash) }
                            )
                        }
                        PropertiesField(visible = !compareOpen) {
                            TextButton(onClick = { compareOpen = true }) {
                                Text(stringResource(R.string.browser_checksums_compare_label))
                            }
                        }
                        PropertiesField(visible = compareOpen) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val compareFocus = remember { FocusRequester() }
                                val focusManager = LocalFocusManager.current
                                val keyboard = LocalSoftwareKeyboardController.current
                                LaunchedEffect(Unit) {
                                    kotlinx.coroutines.delay(160)
                                    compareFocus.requestFocus()
                                }
                                OutlinedTextField(
                                    value = compareHash,
                                    onValueChange = { compareHash = it },
                                    label = { Text(stringResource(R.string.browser_checksums_compare_label)) },
                                    singleLine = true,
                                    trailingIcon = {
                                        IconButton(onClick = {
                                            focusManager.clearFocus()
                                            keyboard?.hide()
                                            compareOpen = false
                                        }) {
                                            Icon(AppSymbols.Close, stringResource(R.string.action_close))
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().focusRequester(compareFocus)
                                        .onFocusChanged { compareFocused = it.hasFocus }
                                )
                                if (compareHash.isNotBlank()) {
                                    val matched = ChecksumCalculator.matchesHash(compareHash, cs.md5) ||
                                        ChecksumCalculator.matchesHash(compareHash, cs.sha1) ||
                                        ChecksumCalculator.matchesHash(compareHash, cs.sha256)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            if (matched) AppSymbols.CheckCircle else AppSymbols.ErrorOutline,
                                            null,
                                            modifier = Modifier.size(18.dp),
                                            tint = if (matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                        )
                                        Text(
                                            stringResource(
                                                if (matched) R.string.browser_checksums_match else R.string.browser_checksums_mismatch
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        SnackbarHost(
            hostState = sheetSnackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
        )
        }
    }
    if (showRename) {
        val currentName = props?.name.orEmpty()
        val isDir = props?.isDir == true
        var draft by remember(props?.path) {
            mutableStateOf(
                TextFieldValue(
                    text = currentName,
                    selection = initialRenameSelection(currentName, isDir)
                )
            )
        }
        var submitting by remember(props?.path) { mutableStateOf(false) }
        var submitError by remember(props?.path) { mutableStateOf<String?>(null) }
        // Do not automatically open the IME while the alert is entering.
        AlertDialog(
            stableWidth = true,
            onDismissRequest = { if (!submitting) showRename = false },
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
                    isError = submitError != null,
                    supportingText = { StableNameSupportingText(submitError) },
                    enabled = !submitting,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    enabled = draft.text.isNotBlank() && draft.text.trim() != props?.name && !submitting,
                    onClick = {
                        val name = draft.text.trim()
                        submitting = true
                        submitError = null
                        target.rename(name) { result ->
                            submitting = false
                            if (result.isSuccess) {
                                showRename = false
                                reloadTick++
                                checksumScope.launch {
                                    sheetSnackbarHostState.showSnackbar(
                                        resources.getString(R.string.browser_renamed_to, name)
                                    )
                                }
                            } else {
                                submitError = formatMutationFailure(
                                    context,
                                    R.string.browser_could_not_rename,
                                    result.exceptionOrNull(),
                                    isRename = true
                                )
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_rename)) }
            },
            dismissButton = {
                TextButton(enabled = !submitting, onClick = { showRename = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    val currentModified = props?.modified
    if (showDatePicker && currentModified != null) {
        val localDate = Instant.ofEpochMilli(currentModified).atZone(ZoneId.systemDefault()).toLocalDate()
        val dateState = rememberDatePickerState(
            initialSelectedDateMillis = localDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                val openTimePicker = rememberDialogChildAction(target) {
                    selectedDate = dateState.selectedDateMillis
                }
                TextButton(
                    enabled = dateState.selectedDateMillis != null,
                    onClick = openTimePicker
                ) { Text(stringResource(R.string.browser_set_time)) }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text(stringResource(R.string.action_cancel)) } }
        ) {
            DialogWindowMotionEffect()
            val dialogFocusManager = LocalFocusManager.current
            val dialogKeyboard = LocalSoftwareKeyboardController.current
            var previousMode by remember { mutableStateOf(dateState.displayMode) }
            LaunchedEffect(dateState.displayMode) {
                if (previousMode != dateState.displayMode && dateState.displayMode == DisplayMode.Picker) {
                    dialogFocusManager.clearFocus(force = true)
                    dialogKeyboard?.hide()
                }
                previousMode = dateState.displayMode
            }
            DatePicker(
                state = dateState,
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        }
    }
    val dateMillis = selectedDate
    if (dateMillis != null && currentModified != null) {
        val zone = ZoneId.systemDefault()
        val original = Instant.ofEpochMilli(currentModified).atZone(zone)
        val timeState = rememberTimePickerState(
            initialHour = original.hour,
            initialMinute = original.minute,
            is24Hour = android.text.format.DateFormat.is24HourFormat(context),
        )
        AlertDialog(
            onDismissRequest = { selectedDate = null },
            title = { Text(stringResource(R.string.browser_set_time)) },
            text = { TimeInput(state = timeState) },
            confirmButton = {
                TextButton(enabled = timeState.isInputValid, onClick = {
                    val date = Instant.ofEpochMilli(dateMillis).atZone(ZoneOffset.UTC).toLocalDate()
                    val oldTime = original.toLocalTime()
                    val time = if (timeState.hour == oldTime.hour && timeState.minute == oldTime.minute) oldTime
                    else LocalTime.of(timeState.hour, timeState.minute)
                    selectedDate = null
                    showDatePicker = false
                    savingMetadata = true
                    target.setModified(date.atTime(time).atZone(zone).toInstant().toEpochMilli()) { result ->
                        savingMetadata = false
                        if (result.isSuccess) reloadTick++
                        checksumScope.launch {
                            sheetSnackbarHostState.showSnackbar(
                                if (result.isSuccess) resources.getString(R.string.browser_date_updated)
                                else formatMutationFailure(
                                    context,
                                    R.string.browser_could_not_change_date,
                                    result.exceptionOrNull()
                                )
                            )
                        }
                    }
                }) { Text(stringResource(R.string.browser_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { selectedDate = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
fun OpenWithDialog(
    apps: List<ResolveInfo>,
    packageManager: android.content.pm.PackageManager,
    onDismiss: () -> Unit,
    onPick: (ResolveInfo) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_open_with), maxLines = 1) },
        text = {
            if (apps.isEmpty()) {
                Text(stringResource(R.string.browser_no_apps_open))
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(apps, key = { it.activityInfo.packageName + it.activityInfo.name }) { app ->
                        val fallbackLabel = remember(app) {
                            app.activityInfo.nonLocalizedLabel?.toString()
                                ?: app.activityInfo.name.substringAfterLast('.')
                        }
                        val label by produceState(initialValue = fallbackLabel, app) {
                            value = withContext(Dispatchers.IO) {
                                runCatching { app.loadLabel(packageManager).toString() }
                                    .getOrDefault(fallbackLabel)
                            }
                        }
                        val icon by produceState<ImageBitmap?>(initialValue = null, app) {
                            value = withContext(Dispatchers.IO) {
                                runCatching { app.loadIcon(packageManager).toBitmap().asImageBitmap() }
                                    .getOrNull()
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(app) }
                                .padding(vertical = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier.size(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                val iconBitmap = icon
                                if (iconBitmap != null) {
                                    Image(
                                        bitmap = iconBitmap,
                                        contentDescription = null,
                                        modifier = Modifier.size(32.dp)
                                    )
                                } else {
                                    Icon(
                                        AppSymbols.Android,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Text(
                                label,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 12.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

suspend fun prepareFileForExternal(
    context: Context,
    file: File,
    stageFile: (suspend (File) -> Result<File>)? = null
): Result<File> = withContext(Dispatchers.IO) {
    if (!canStageForExternal(context, file)) {
        return@withContext Result.failure(SecurityException("Refusing to expose private app data"))
    }
    val path = file.absolutePath
    val restrictedAndroid = isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)
    val directlyShareable = !restrictedAndroid &&
        runCatching { file.canRead() }.getOrDefault(false) &&
        runCatching {
            safeFileProviderUri(context, file)
        }.isSuccess
    if (directlyShareable) return@withContext Result.success(file)
    if (stageFile == null) return@withContext Result.failure(SecurityException("File requires external handoff staging"))
    val staged = stageFile(file).getOrElse { return@withContext Result.failure(it) }
    runCatching { safeFileProviderUri(context, staged) }.onFailure {
        if (staged != file) ShareStaging.discard(context.cacheDir, staged)
    }.map { staged }
}

suspend fun shareFiles(
    context: Context,
    files: List<File>,
    stageFile: suspend (File) -> Result<File>
): Result<Unit> {
    if (files.isEmpty()) return Result.failure(IllegalStateException("Nothing to share"))
    if (files.size == 1 && withContext(Dispatchers.IO) { files.first().isDirectory }) {
        return shareFiles(context, files)
    }
    val hasDir = withContext(Dispatchers.IO) { files.any { it.isDirectory } }
    if (hasDir) return Result.failure(IllegalStateException("Cannot share folders"))
    val resolved = ArrayList<File>(files.size)
    val newlyStaged = ArrayList<File>()
    var handedOff = false
    try {
        for (file in files) {
            val prepared = prepareFileForExternal(context, file, stageFile)
            val staged = prepared.getOrElse { return Result.failure(it) }
            resolved.add(staged)
            if (file != staged) newlyStaged.add(staged)
        }
        return shareFiles(context, resolved).also { handedOff = it.isSuccess }
    } finally {
        if (!handedOff) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            newlyStaged.forEach { ShareStaging.discard(context.cacheDir, it) }
        }
    }
}

fun shareFiles(context: Context, files: List<File>): Result<Unit> = runCatching {
    if (files.isEmpty()) error("Nothing to share")
    if (files.size == 1 && files.first().isDirectory) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, files.first().absolutePath)
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
        return@runCatching
    }
    if (files.any { it.isDirectory }) error("Cannot share folders")
    if (files.size == 1) {
        val uri = safeFileProviderUri(context, files.first())
        val intent = Intent(Intent.ACTION_SEND)
            .setType(context.contentResolver.getType(uri) ?: "*/*")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newRawUri(files.first().name, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
        return@runCatching
    }
    val uris = ArrayList(files.map {
        safeFileProviderUri(context, it)
    })
    val intent = Intent(Intent.ACTION_SEND_MULTIPLE)
        .setType("*/*")
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        .apply {
            clipData = ClipData.newRawUri(files.first().name, uris.first()).also { clip ->
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
        }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share)))
}

fun copyPath(context: Context, file: File, quote: Boolean = false) = copyPaths(context, listOf(file), quote)

fun copyPaths(context: Context, files: List<File>, quote: Boolean = false) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText("paths", joinPaths(files, quote)))
}

internal fun joinPaths(files: List<File>, quote: Boolean): String =
    files.joinToString(" ") { formatClipboardPath(it.absolutePath, quote) }

internal fun ResolveInfo.isKArchiverText(context: Context): Boolean =
    activityInfo.packageName == context.packageName &&
        (activityInfo.name == "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity" ||
            activityInfo.name == "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity")

internal suspend fun queryArchiveOpenWith(context: Context, entryPath: String): List<ResolveInfo> {
    // Handler discovery has no file or grant. Use the same provider scheme
    // without creating or exposing a general-cache placeholder.
    val name = entryPath.substringAfterLast('/')
    if (name.isBlank() || name == "." || name == "..") return emptyList()
    val uri = Uri.Builder().scheme("content").authority("${context.packageName}.provider")
        .appendPath("share_out").appendPath("chooser").appendPath(name).build()
    return withContext(Dispatchers.IO) {
        queryOpenWithUri(context, File(name), FormatRegistry.forExtension(File(name).extension).mime, uri, inspectFile = false)
    }
}

suspend fun queryOpenWith(
    context: Context,
    file: File,
    mime: String,
    stageFile: (suspend (File) -> Result<File>)? = null
): List<ResolveInfo> =
    withContext(Dispatchers.IO) {
        val target = if (stageFile != null) {
            prepareFileForExternal(context, file, stageFile).getOrNull() ?: return@withContext emptyList()
        } else {
            file
        }
        val uri = runCatching {
            safeFileProviderUri(context, target)
        }.getOrNull() ?: return@withContext emptyList()
        queryOpenWithUri(context, target, mime, uri)
    }

private fun queryOpenWithUri(
    context: Context, target: File, mime: String, uri: Uri, inspectFile: Boolean = true
): List<ResolveInfo> {
    val pm = context.packageManager
    fun query(type: String) = pm.queryIntentActivities(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addCategory(Intent.CATEGORY_DEFAULT),
        0
    )
    val found = query(mime).ifEmpty { query("*/*") }
    val textAlias = "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
    val textActivity = "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity"
    val filtered = found.filter {
        it.activityInfo.packageName != context.packageName ||
            it.activityInfo.name == textAlias ||
            it.activityInfo.name == textActivity
    }.toMutableList()
    val offerTextEditor = FormatRegistry.isTextFile(target.name) ||
        target.extension.equals("svg", ignoreCase = true) ||
        (inspectFile && FormatRegistry.isUnrecognizedFile(target.name) &&
            FormatRegistry.isPlainTextFileCandidate(target, maxBytes = Long.MAX_VALUE))
    if (offerTextEditor &&
        filtered.none { it.activityInfo.packageName == context.packageName }
    ) {
        val ownText = query("text/plain").firstOrNull {
            it.activityInfo.packageName == context.packageName &&
                (it.activityInfo.name == textAlias || it.activityInfo.name == textActivity)
        }
        if (ownText != null) filtered.add(0, ownText)
    }
    return filtered.distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }
}

fun launchOpenWith(
    context: Context,
    file: File,
    mime: String,
    app: ResolveInfo,
    originalFile: File? = null
): Result<Unit> =
    runCatching {
        if (app.activityInfo.packageName == context.packageName &&
            (app.activityInfo.name == "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity" ||
                app.activityInfo.name == "com.kerneldroid.karchiver.text.ui.KArchiverTextActivity")
        ) {
            val directFile = originalFile ?: file
            val intent = KArchiverTextRuntime.createLaunchIntent(
                context,
                TextDocumentSource.LocalFile(directFile.absolutePath, TextAccessMode.LOCAL_WRITABLE)
            ).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            return@runCatching
        }
        if (needsInstallPermission(context, file, mime, app)) {
            val settings = Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri()
            )
            if (context !is android.app.Activity) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            return@runCatching
        }
        val uri = safeFileProviderUri(context, file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setClassName(app.activityInfo.packageName, app.activityInfo.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

private fun needsInstallPermission(context: Context, file: File, mime: String, app: ResolveInfo): Boolean {
    val isApk = mime == "application/vnd.android.package-archive" ||
        file.extension.equals("apk", ignoreCase = true)
    if (!isApk || app.activityInfo.packageName == context.packageName) return false
    val system = (app.activityInfo.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
    return system && !context.packageManager.canRequestPackageInstalls()
}

@Composable
private fun PropRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ChecksumRow(
    label: String,
    hash: String,
    copied: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    if (copied) {
                        Text(
                            stringResource(R.string.browser_checksums_copied),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Text(
                    hash,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onClick,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    AppSymbols.ContentCopy,
                    stringResource(R.string.action_copy),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
