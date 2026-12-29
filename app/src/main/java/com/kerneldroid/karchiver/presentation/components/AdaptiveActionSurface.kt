package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.kerneldroid.karchiver.R

/** Choose from the current app window, not the hardware type or screen orientation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdaptiveActionSurface(
    onDismiss: () -> Unit,
    skipPartiallyExpanded: Boolean = false,
    contentHandlesInsets: Boolean = false,
    stableDialogBodyHeight: Dp? = null,
    content: @Composable () -> Unit
) {
    val stateHolder = rememberSaveableStateHolder()
    val body: @Composable () -> Unit = { stateHolder.SaveableStateProvider("body", content) }
    if (rememberAdaptiveLayoutInfo().isMediumOrExpanded) {
        BasicAlertDialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            DialogWindowMotionEffect()
            // BasicAlertDialog applies Material's dialog width bounds. Keep the dismiss
            // action outside the scrolling body even in a short desktop window.
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
                    Box(Modifier.weight(1f, fill = false)) {
                        if (stableDialogBodyHeight != null) {
                            StableDialogViewport(stableDialogBodyHeight) { body() }
                        } else body()
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 4.dp)
                    ) { Text(stringResource(R.string.action_close)) }
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = if (skipPartiallyExpanded) {
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
                )
            } else {
                rememberBottomSheetState(initialValue = SheetValue.Hidden)
            },
            contentWindowInsets = {
                if (contentHandlesInsets) WindowInsets(0, 0, 0, 0) else BottomSheetDefaults.modalWindowInsets
            }
        ) { body() }
    }
}
