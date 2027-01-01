@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion

val LocalTranslucentFab = compositionLocalOf { false }

/**
 * Renders an elevated composable with [alpha] without clipping its outer shadow halo and
 * without altering its reported layout size or shifting sibling composables.
 */
internal fun Modifier.translucentShadowLayer(
    alpha: Float,
    bleed: Dp = 20.dp
): Modifier = this
    .layout { measurable, constraints ->
        val pad = bleed.roundToPx()
        val maxW = if (constraints.hasBoundedWidth) {
            (constraints.maxWidth.toLong() + pad * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val maxH = if (constraints.hasBoundedHeight) {
            (constraints.maxHeight.toLong() + pad * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val expanded = Constraints(
            minWidth = (constraints.minWidth + pad * 2).coerceAtMost(maxW),
            maxWidth = maxW,
            minHeight = (constraints.minHeight + pad * 2).coerceAtMost(maxH),
            maxHeight = maxH
        )
        val placeable = measurable.measure(expanded)
        layout(
            width = (placeable.width - pad * 2).coerceAtLeast(0),
            height = (placeable.height - pad * 2).coerceAtLeast(0)
        ) {
            placeable.place(-pad, -pad)
        }
    }
    .graphicsLayer {
        this.alpha = alpha
    }
    .padding(bleed)

enum class CreateKind { FOLDER, FILE }

@Composable
fun CreateFabMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onCreateFolder: () -> Unit,
    onCreateFile: () -> Unit,
    modifier: Modifier = Modifier,
    translucent: Boolean = LocalTranslucentFab.current
) {
    // Keep expanded actions fully opaque over the scrim for maximum legibility, and apply
    // alpha via translucentShadowLayer so the offscreen buffer never clips the FAB shadow
    // or shifts sibling layout.
    val fabAlpha by animateFloatAsState(
        targetValue = if (translucent && !expanded) 0.72f else 1f,
        animationSpec = KArchiverMotion.fastFade,
        label = "createFabAlpha"
    )
    FloatingActionButtonMenu(
        expanded = expanded,
        modifier = modifier,
        button = {
            ToggleFloatingActionButton(
                checked = expanded,
                onCheckedChange = onExpandedChange,
                modifier = Modifier.translucentShadowLayer(fabAlpha, bleed = 20.dp)
            ) {
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 45f else 0f,
                    animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                    label = "fabRotation"
                )
                val iconTint by animateColorAsState(
                    targetValue = if (expanded) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
                    animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "fabIconTint"
                )
                Icon(
                    imageVector = AppSymbols.Add,
                    contentDescription = stringResource(R.string.browser_create),
                    tint = iconTint,
                    modifier = Modifier.rotate(rotation)
                )
            }
        }
    ) {
        FloatingActionButtonMenuItem(
            onClick = { onExpandedChange(false); onCreateFolder() },
            icon = { Icon(AppSymbols.CreateNewFolder, null) },
            text = { Text(stringResource(R.string.browser_new_folder)) }
        )
        FloatingActionButtonMenuItem(
            onClick = { onExpandedChange(false); onCreateFile() },
            icon = { Icon(AppSymbols.NoteAdd, null) },
            text = { Text(stringResource(R.string.browser_new_file)) }
        )
    }
}

@Composable
fun CreateNameDialog(
    kind: CreateKind,
    existingNames: Set<String> = emptySet(),
    isSubmitting: Boolean = false,
    submitError: String? = null,
    onInputChange: () -> Unit = {},
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val defaultFolderName = stringResource(R.string.browser_new_folder)
    val defaultFileName = stringResource(R.string.browser_new_file_name)
    var name by rememberSaveable(kind) {
        mutableStateOf(if (kind == CreateKind.FOLDER) defaultFolderName else defaultFileName)
    }
    val trimmed = name.trim()
    val hasCollision = trimmed.isNotEmpty() && trimmed in existingNames
    val errorText = when {
        hasCollision -> stringResource(R.string.browser_name_already_exists)
        submitError != null -> submitError
        else -> null
    }
    AlertDialog(
        stableWidth = true,
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        icon = {
            Icon(
                if (kind == CreateKind.FOLDER) AppSymbols.CreateNewFolder else AppSymbols.NoteAdd,
                null
            )
        },
        title = {
            Text(
                stringResource(
                    if (kind == CreateKind.FOLDER) R.string.browser_new_folder else R.string.browser_new_file
                )
            )
        },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    onInputChange()
                },
                label = { Text(stringResource(R.string.word_name)) },
                isError = errorText != null,
                supportingText = { StableNameSupportingText(errorText) },
                enabled = !isSubmitting,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                enabled = trimmed.isNotEmpty() && !hasCollision && !isSubmitting,
                onClick = { onConfirm(trimmed) }
            ) {
                Text(stringResource(R.string.browser_create))
            }
        },
        dismissButton = {
            TextButton(enabled = !isSubmitting, onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
