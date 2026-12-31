@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.kerneldroid.karchiver.presentation.components.AdaptiveActionSurface
import com.kerneldroid.karchiver.presentation.components.KArchiverPasswordField
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.kerneldroid.karchiver.presentation.components.SecureWindowEffect
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.presentation.components.sortLabel
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import com.kerneldroid.karchiver.presentation.storage.isWithin
import com.kerneldroid.karchiver.text.ui.FolderPickerItem
import com.kerneldroid.karchiver.text.ui.KArchiverFolderPickerDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun VolumePickerDialog(
    current: File,
    volumes: List<AppVolume>,
    onPick: (AppVolume) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(AppSymbols.Storage, null) },
        title = { Text(stringResource(R.string.browser_storage_volumes)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (volumes.isEmpty()) {
                    Text(
                        stringResource(R.string.browser_no_volumes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                volumes.forEach { volume ->
                    VolumeRow(volume = volume, current = current, onPick = { onPick(volume) })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        }
    )
}

@Composable
internal fun VolumeRow(
    volume: AppVolume,
    current: File,
    onPick: () -> Unit
) {
    val selected = current.isWithin(volume.root)
    ListItem(
        supportingContent = {
            Text(volume.root.absolutePath, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = {
            Icon(
                if (volume.isPrimary) AppSymbols.Smartphone
                else if (volume.kind == VolumeKind.USB) AppSymbols.Usb
                else AppSymbols.SdStorage,
                null
            )
        },
        trailingContent = {
            if (selected) Icon(AppSymbols.Check, null)
        },
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else Color.Transparent
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onPick)
    ) {
        Text(volume.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}


@Composable
internal fun SheetActionRow(icon: AppSymbol, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun ExtractDestRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun FolderPickerDialog(
    startDir: File,
    vm: BrowserViewModel,
    saveName: String? = null,
    onPick: (File) -> Unit,
    onDismiss: () -> Unit
) {
    KArchiverFolderPickerDialog(
        startPath = startDir.absolutePath,
        title = if (saveName == null) stringResource(R.string.browser_choose_folder)
            else stringResource(R.string.browser_incoming_save_title, saveName),
        confirmLabel = stringResource(
            if (saveName == null) R.string.browser_select_this_folder else R.string.browser_incoming_save_here
        ),
        cancelLabel = stringResource(R.string.action_cancel),
        emptyLabel = stringResource(R.string.browser_no_subfolders),
        upContentDescription = stringResource(R.string.browser_up),
        listSubfolders = { path ->
            vm.listSubfolders(File(path)).map { FolderPickerItem(it.absolutePath, it.name) }
        },
        onPick = { dirPath, _ -> onPick(File(dirPath)) },
        onDismiss = onDismiss
    )
}

@Composable
internal fun SortSheet(state: BrowserUiState, vm: BrowserViewModel, onDismiss: () -> Unit) {
    AdaptiveActionSurface(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(stringResource(R.string.browser_sort_and_view), style = MaterialTheme.typography.titleLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SortBy.entries.forEachIndexed { index, sort ->
                    SegmentedButton(
                        selected = state.sortBy == sort,
                        onClick = { vm.setSort(sort) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = SortBy.entries.size),
                        label = { Text(sortLabel(sort), maxLines = 1) }
                    )
                }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = state.ascending,
                    onClick = { vm.setAscending(true) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    icon = { Icon(AppSymbols.ArrowUpward, null) },
                    label = { Text(stringResource(R.string.browser_sort_ascending), maxLines = 1) }
                )
                SegmentedButton(
                    selected = !state.ascending,
                    onClick = { vm.setAscending(false) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    icon = { Icon(AppSymbols.ArrowDownward, null) },
                    label = { Text(stringResource(R.string.browser_sort_descending), maxLines = 1) }
                )
            }
            Text(stringResource(R.string.browser_view), style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = state.viewMode == ViewMode.LIST,
                    onClick = { vm.setViewMode(ViewMode.LIST) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    icon = { Icon(AppSymbols.ViewAgenda, null) },
                    label = { Text(stringResource(R.string.view_list)) }
                )
                SegmentedButton(
                    selected = state.viewMode == ViewMode.GRID,
                    onClick = { vm.setViewMode(ViewMode.GRID) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    icon = { Icon(AppSymbols.GridView, null) },
                    label = { Text(stringResource(R.string.view_grid)) }
                )
            }
            Text(stringResource(R.string.browser_filter_title), style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val filterOptions = listOf(
                    TypeFilter.ALL to R.string.library_history_filter_all,
                    TypeFilter.FOLDERS to R.string.library_history_filter_folders,
                    TypeFilter.FILES to R.string.library_history_filter_files,
                )
                filterOptions.forEachIndexed { index, (option, labelRes) ->
                    SegmentedButton(
                        selected = state.typeFilter == option,
                        onClick = { vm.setTypeFilter(option) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = filterOptions.size),
                        label = { Text(stringResource(labelRes), maxLines = 1) }
                    )
                }
            }
        }
    }
}

internal data class ExtractPasswordRetry(
    val file: File,
    val dest: File,
    val isNewFolder: Boolean,
    val deleteAfter: ArchiveDeletionPlan?,
    @androidx.annotation.StringRes val errorRes: Int,
)

internal data class ExtractLimitRetry(
    val file: File,
    val dest: File,
    val password: String,
    val isNewFolder: Boolean,
    val deleteAfter: ArchiveDeletionPlan?,
    val reason: String,
)

@Composable
internal fun CompressionPasswordField(state: TextFieldState, label: String) {
    SecureWindowEffect()
    var visible by remember { mutableStateOf(false) }
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        shape = RoundedCornerShape(16.dp),
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        textObfuscationCharacter = '·',
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) AppSymbols.VisibilityOff else AppSymbols.Visibility,
                    stringResource(if (visible) R.string.browser_hide_password else R.string.browser_show_password),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun EncryptFileListOption(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                stringResource(R.string.browser_encrypt_file_list),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                stringResource(R.string.browser_encrypt_file_list_sub),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String? = null,
    isError: Boolean = false,
    errorText: String? = null,
    onDone: (() -> Unit)? = null,
) {
    KArchiverPasswordField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        isError = isError,
        errorText = errorText,
        onDone = onDone,
    )
}

/** Register with the focused preview dialog window, not the underlying activity.
 * The provider is scoped to this handler so nested dialogs retain their own owner. */
@Composable
internal fun PreviewWindowBackHandler(onBack: () -> Unit) {
    val windowOwner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
    if (windowOwner != null) {
        CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides windowOwner) {
            BackHandler(onBack = onBack)
        }
    } else {
        BackHandler(onBack = onBack)
    }
}

@Composable
internal fun PreviewSheet(
    archive: File,
    preview: ArchivePreviewUiState,
    viewMode: ViewMode,
    elevationMode: String = "off",
    barLifted: Boolean = false,
    fallbackExtractDir: File? = null,
    sortBy: SortBy = SortBy.NAME,
    sortAscending: Boolean = true,
    foldersFirst: Boolean = true,
    onDismiss: () -> Unit,
    onExitToFolder: (File) -> Unit,
    onUnlock: (String) -> Unit,
    onRetry: () -> Unit = { onUnlock("") }
) {
    SecureWindowEffect()
    val needsPassword = preview.error == R.string.browser_password_required ||
        preview.error == R.string.browser_wrong_password
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    val scope = rememberCoroutineScope()
    var closeInProgress by remember { mutableStateOf(false) }
    fun hideThen(action: () -> Unit) {
        if (closeInProgress) return
        closeInProgress = true
        scope.launch {
            try {
                if (sheetState.isVisible || sheetState.targetValue != SheetValue.Hidden) {
                    sheetState.hide()
                }
                if (!sheetState.isVisible) action()
            } finally {
                closeInProgress = false
            }
        }
    }
    // Keep one Back owner from the first frame of the preview through loading,
    // unlocking, errors and the explorer. Never unmount both modal windows
    // while waiting for a delayed spinner after an incoming action.
    val sheetBandColor = if (barLifted) MaterialTheme.colorScheme.surfaceContainer
        else MaterialTheme.colorScheme.surfaceContainerLow
    ModalBottomSheet(
        onDismissRequest = { if (!closeInProgress) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = sheetBandColor,
        // Material's sheet-wide predictive Back competes with the explorer's
        // folder/selection handler. Disable only that default dismissal; the
        // focused dialog has an explicit handler in every preview phase.
        properties = ModalBottomSheetProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            shouldDismissOnBackPress = false
        )
    ) {
        // Both branches own the same sheet anchor from the first loading frame.
        val previewViewport = Modifier.fillMaxWidth().fillMaxHeight(0.88f)
        val listing = preview.listing
        if (listing != null && !needsPassword && !preview.isLoading) {
            ArchiveExplorerRoute(
                archive = archive,
                password = preview.passwordUsed,
                viewMode = viewMode,
                elevationMode = elevationMode,
                fallbackExtractDir = fallbackExtractDir,
                initialListing = listing,
                initialNotice = preview.securityNotice,
                sortBy = sortBy,
                sortAscending = sortAscending,
                foldersFirst = foldersFirst,
                onClose = { hideThen(onDismiss) },
                modifier = previewViewport,
                onExitToFolder = { folder -> hideThen { onExitToFolder(folder) } }
            )
        } else {
            PreviewWindowBackHandler { hideThen(onDismiss) }
            var password by remember(archive, preview.error) { mutableStateOf("") }
            fun unlock() {
                if (password.isEmpty()) return
                val entered = password
                password = ""
                onUnlock(entered)
            }
            Column(
                modifier = previewViewport.verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(archive.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (preview.isLoading) {
                    Text(stringResource(R.string.browser_working_with_archive), style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    preview.error?.let { error ->
                        Text(
                            stringResource(error),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (error == R.string.browser_password_required)
                                MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                        )
                    }
                    if (needsPassword) {
                        PasswordField(
                            value = password,
                            onValueChange = { password = it },
                            label = stringResource(R.string.word_password),
                            isError = preview.error == R.string.browser_wrong_password,
                            onDone = ::unlock
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = { hideThen(onDismiss) }) {
                        Text(stringResource(if (preview.isLoading || needsPassword) R.string.action_cancel else R.string.action_close))
                    }
                    if (needsPassword && !preview.isLoading) {
                        Button(onClick = ::unlock, enabled = password.isNotEmpty()) {
                            Text(stringResource(R.string.browser_unlock))
                        }
                    } else if (!preview.isLoading && canRetryIsolatedPreview(preview.error)) {
                        Button(onClick = onRetry) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }
            }
        }
    }
}
