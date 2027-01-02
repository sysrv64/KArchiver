@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FormatRegistry
import kotlin.math.roundToInt

internal data class FileContextActions(
    val onOpenOrExtract: (FileItem) -> Unit,
    val onCopy: (FileItem) -> Unit,
    val onCut: (FileItem) -> Unit,
    val onRename: (FileItem) -> Unit,
    val onCompress: (FileItem) -> Unit,
    val onProperties: (FileItem) -> Unit,
    val onDelete: (FileItem) -> Unit
)

@Composable
private fun FileContextMenu(
    item: FileItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    actions: FileContextActions
) {
    val isArchive = !item.isDirectory && FormatRegistry.isArchiveFile(item.name)
    DropdownMenuPopup(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(index = 0, count = 2)
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (isArchive) stringResource(R.string.action_extract)
                        else if (item.isDirectory) stringResource(R.string.word_folder)
                        else stringResource(R.string.action_open_with)
                    )
                },
                trailingIcon = {
                    Icon(
                        if (isArchive) AppSymbols.Archive
                        else if (item.isDirectory) AppSymbols.FolderOpen
                        else AppSymbols.OpenInNew,
                        null,
                        Modifier.size(20.dp)
                    )
                },
                onClick = { onDismiss(); actions.onOpenOrExtract(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_copy)) },
                trailingIcon = { Icon(AppSymbols.ContentCopy, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCopy(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cut)) },
                trailingIcon = { Icon(AppSymbols.ContentCut, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCut(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_rename)) },
                trailingIcon = { Icon(AppSymbols.Edit, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onRename(item) }
            )
        }
        Spacer(Modifier.height(MenuDefaults.GroupSpacing))
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(index = 1, count = 2)
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_compress)) },
                trailingIcon = { Icon(AppSymbols.Archive, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onCompress(item) }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_properties)) },
                trailingIcon = { Icon(AppSymbols.Info, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); actions.onProperties(item) }
            )
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(R.string.action_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                },
                trailingIcon = {
                    Icon(
                        AppSymbols.Delete,
                        null,
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                },
                onClick = { onDismiss(); actions.onDelete(item) }
            )
        }
    }
}

/** The popup measures a point at the physical click, not the full file row/card. */
@Composable
internal fun FileActionMenuHost(
    item: FileItem,
    actions: FileContextActions?,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    var expanded by remember(item.file.absolutePath) { mutableStateOf(false) }
    var click by remember(item.file.absolutePath) { mutableStateOf<IntOffset?>(null) }
    val input = if (actions == null) Modifier else Modifier
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (isFileMenuShortcut(key.keyCode, key.isShiftPressed,
                    key.isAltPressed || key.isCtrlPressed || key.isMetaPressed)) {
                // Open on key-up so the new popup does not also receive the invocation.
                if (key.action == android.view.KeyEvent.ACTION_UP && !key.isCanceled) {
                    click = null
                    expanded = true
                }
                true
            } else false
        }
        .pointerInput(item.file.absolutePath) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        val pos = (event.changes.firstOrNull { it.pressed } ?: event.changes.firstOrNull())?.position ?: continue
                        click = IntOffset(
                            pos.x.roundToInt().coerceIn(0, size.width),
                            pos.y.roundToInt().coerceIn(0, size.height)
                        )
                        expanded = true
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
    Box(modifier.then(input)) {
        content()
        if (actions != null) {
            val point = click
            // absoluteOffset is intentional: pointer coordinates aren't mirrored in RTL.
            // A keyboard invocation instead uses the logical leading edge of the focused item.
            val anchor = if (point == null) Modifier.align(Alignment.BottomStart)
                else Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { point }
            Box(anchor.size(0.dp)) {
                FileContextMenu(item, expanded, { expanded = false }, actions)
            }
        }
    }
}
