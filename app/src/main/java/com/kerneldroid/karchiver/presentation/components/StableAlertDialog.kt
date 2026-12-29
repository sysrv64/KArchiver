package com.kerneldroid.karchiver.presentation.components

import android.view.View
import android.view.Window
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.kerneldroid.karchiver.R
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun dialogWindowFromView(view: View): Window? {
    var parent = view.parent
    while (parent != null) {
        if (parent is DialogWindowProvider) return parent.window
        parent = parent.parent
    }
    return null
}

/** The app theme defines the first-enter animation. Also bind the owned Compose
 * dialog window explicitly: Compose uses its own floating ContextThemeWrapper.
 * Never write the attributes repeatedly during recomposition or touch the activity window. */
@Composable
internal fun DialogWindowMotionEffect() {
    val window = dialogWindowFromView(LocalView.current)
    DisposableEffect(window) {
        if (window != null && window.attributes.windowAnimations != R.style.Animation_KArchiver_Dialog) {
            window.setWindowAnimations(R.style.Animation_KArchiver_Dialog)
        }
        onDispose { }
    }
}

/** Keep Material's actual alert layout, semantics, button wrapping and dismissal.
 * Short alerts stay compact. Long asynchronous forms can choose a single width
 * constrained by the native window and Material's 560dp maximum. */
@Composable
internal fun StableAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
    stableWidth: Boolean = false,
    stableHeight: Dp? = null,
) {
    val widthModifier = if (stableWidth) modifier.widthIn(max = 560.dp).fillMaxWidth() else modifier
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            DialogWindowMotionEffect()
            confirmButton()
        },
        modifier = if (stableHeight != null) widthModifier.height(stableHeight) else widthModifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = if (stableHeight != null && text != null) {
            {
                // Material measures title/actions first and weights its text slot.
                // Fill only that remaining space; even a wrapping footer cannot
                // change the window height. The body remains scrollable.
                Box(Modifier.fillMaxSize(), propagateMinConstraints = true) { text() }
            }
        } else text,
        shape = shape,
        containerColor = containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = tonalElevation,
        properties = properties,
    )
}

/** A content-state-independent viewport; height() obeys the actual remaining
 * Material alert constraints (including narrow windows, buttons and IME). Its
 * children may scroll; the native window no longer chases each measured row. */
@Composable
internal fun StableDialogViewport(
    preferredHeight: Dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth().height(preferredHeight),
        propagateMinConstraints = true,
        content = content,
    )
}

@Composable
internal fun StableDialogScrollColumn(
    preferredHeight: Dp,
    spacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().height(preferredHeight).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

/** Reserve the normal validation footprint before asynchronous name checks complete.
 * The empty placeholder has no hidden text or accessibility action. Long errors may
 * still grow naturally instead of clipping important feedback. */
@Composable
internal fun StableNameSupportingText(error: String?) {
    if (error != null) {
        Text(error, minLines = 2)
    } else {
        val lineHeight = MaterialTheme.typography.bodySmall.lineHeight
        val reserve = with(LocalDensity.current) { lineHeight.toDp() * 2 }
        Spacer(Modifier.height(reserve))
    }
}

/** A child modal should not race a still-focused parent's IME animation.
 * When the keyboard is actually visible, wait for its inset to clear rather than
 * sleeping for a guessed animation duration. A bounded fallback handles OEMs
 * that fail to dispatch the final inset. No delay when no IME is present. */
@Composable
internal fun rememberDialogChildAction(identity: Any? = Unit, onOpen: () -> Unit): () -> Unit {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val scope = rememberCoroutineScope()
    val latestOpen by rememberUpdatedState(onOpen)
    val latestIdentity by rememberUpdatedState(identity)
    var pending by remember(identity) { mutableStateOf<Job?>(null) }
    DisposableEffect(identity) { onDispose { pending?.cancel() } }
    return {
        if (pending?.isActive != true && identity == latestIdentity) {
            // Install the job before starting it: even an immediate action cannot
            // be launched twice by taps already queued in the same frame.
            val request = scope.launch(start = CoroutineStart.LAZY) {
                val imeVisible = ime.getBottom(density) > 0
                focus.clearFocus()
                keyboard?.hide()
                if (imeVisible) {
                    withTimeoutOrNull(550L) {
                        snapshotFlow { ime.getBottom(density) }.first { it == 0 }
                    }
                }
                if (identity == latestIdentity) latestOpen()
                withFrameNanos { }
            }
            pending = request
            request.start()
        }
    }
}
