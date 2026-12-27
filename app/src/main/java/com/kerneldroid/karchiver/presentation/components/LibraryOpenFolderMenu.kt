@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R

@Composable
internal fun LibraryOpenFolderItem(enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.library_open_in_folder)) },
        leadingIcon = { Icon(AppSymbols.FolderOpen, null, Modifier.size(20.dp)) },
        enabled = enabled,
        onClick = onClick
    )
}

@Composable
internal fun LibraryOpenFolderMenu(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compactGrid: Boolean = false,
    visible: Boolean = true
) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, visible) { if (!enabled || !visible) expanded = false }
    if (compactGrid) {
        GridCornerMenuButton(
            visible = visible,
            expanded = expanded,
            onExpandChange = { expanded = it },
            contentDescription = stringResource(R.string.library_desc_more_options),
            modifier = modifier,
            enabled = enabled
        ) {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 1)) {
                LibraryOpenFolderItem(enabled) {
                    expanded = false
                    onOpen()
                }
            }
        }
    } else {
        Box(modifier) {
            IconButton(onClick = { expanded = true }, enabled = enabled) {
                Icon(AppSymbols.MoreVert, stringResource(R.string.library_desc_more_options))
            }
            DropdownMenuPopup(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
                DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 1)) {
                    LibraryOpenFolderItem(enabled) {
                        expanded = false
                        onOpen()
                    }
                }
            }
        }
    }
}
