package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.Icon
import com.kerneldroid.karchiver.presentation.components.SymbolIcon

import android.content.Context
import android.os.Environment
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import java.io.File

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
