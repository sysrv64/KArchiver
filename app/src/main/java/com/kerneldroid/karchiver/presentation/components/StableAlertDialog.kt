package com.kerneldroid.karchiver.presentation.components

import androidx.core.graphics.drawable.toDrawable
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.WindowCompat
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val StableDialogCardTag = "stable-dialog-card"

internal fun dialogSizeSpring() = spring<IntSize>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 760f,
    visibilityThreshold = IntSize.VisibilityThreshold
)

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

/** Configure a fixed full-viewport transparent dialog window ONCE so Compose can
 * animate card height smoothly on RenderThread without WindowManager recentering
 * or resizing the native window on every frame. */
@Composable
internal fun FixedViewportDialogWindowEffect() {
    val window = dialogWindowFromView(LocalView.current)
    DisposableEffect(window) {
        if (window != null) {
            if (window.attributes.windowAnimations != R.style.Animation_KArchiver_Dialog) {
                window.setWindowAnimations(R.style.Animation_KArchiver_Dialog)
            }
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            window.setBackgroundDrawable(android.graphics.Color.TRANSPARENT.toDrawable())
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        onDispose { }
    }
}

/** Fixed-viewport Compose Dialog host: the native window stays MATCH_PARENT x MATCH_PARENT
 * so content height transitions (format switches, Space Check, tabs) glide smoothly at
 * full frame rate with zero WindowManager jump. */
@Composable
internal fun SmoothDialogHost(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    secureContent: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (secureContent) SecureWindowEffect()
    val latestDismiss by rememberUpdatedState(onDismissRequest)
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = properties.dismissOnClickOutside,
            securePolicy = if (secureContent) SecureFlagPolicy.SecureOn else properties.securePolicy,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        )
    ) {
        FixedViewportDialogWindowEffect()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (properties.dismissOnClickOutside) {
                        Modifier.pointerInput(Unit) {
                            detectTapGestures { latestDismiss() }
                        }
                    } else Modifier
                )
                .safeDrawingPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier.pointerInput(Unit) {
                    detectTapGestures { }
                }
            ) {
                content()
            }
        }
    }
}

/** Material 3 alert card rendered inside a fixed-viewport [SmoothDialogHost].
 * Height wraps naturally until the safe window bounds are reached, and smoothly
 * animates on content changes when animations are enabled (zero native window shift). */
@OptIn(ExperimentalLayoutApi::class)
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
    animateSize: Boolean = true,
    secureContent: Boolean = false,
) {
    val motion = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val cardModifier = (if (stableWidth) {
        Modifier.widthIn(min = 280.dp, max = 560.dp).then(modifier).fillMaxWidth()
    } else {
        Modifier.widthIn(min = 280.dp, max = 560.dp).then(modifier)
    }).testTag(StableDialogCardTag)

    SmoothDialogHost(
        onDismissRequest = onDismissRequest,
        properties = properties,
        secureContent = secureContent,
    ) {
        Surface(
            modifier = cardModifier,
            shape = shape,
            color = containerColor,
            tonalElevation = tonalElevation,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                if (icon != null) {
                    CompositionLocalProvider(LocalContentColor provides iconContentColor) {
                        Box(
                            modifier = Modifier
                                .padding(bottom = 16.dp)
                                .align(Alignment.CenterHorizontally)
                        ) { icon() }
                    }
                }
                if (title != null) {
                    CompositionLocalProvider(
                        LocalContentColor provides titleContentColor,
                        LocalTextStyle provides MaterialTheme.typography.headlineSmall
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(bottom = 16.dp)
                                .align(if (icon == null) Alignment.Start else Alignment.CenterHorizontally)
                        ) { title() }
                    }
                }
                if (text != null) {
                    CompositionLocalProvider(
                        LocalContentColor provides textContentColor,
                        LocalTextStyle provides MaterialTheme.typography.bodyMedium
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(weight = 1f, fill = false)
                                .padding(bottom = 24.dp)
                                .align(Alignment.Start)
                                .then(
                                    if (motion && animateSize) {
                                        Modifier.animateContentSize(
                                            animationSpec = dialogSizeSpring(),
                                            alignment = Alignment.TopStart
                                        )
                                    } else Modifier
                                )
                        ) { text() }
                    }
                }
                Box(modifier = Modifier.align(Alignment.End)) {
                    CompositionLocalProvider(
                        LocalContentColor provides MaterialTheme.colorScheme.primary,
                        LocalTextStyle provides MaterialTheme.typography.labelLarge
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            dismissButton?.invoke()
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

/** Material reserves room for the title and footer before measuring this body.
 * The scroll container wraps its content until the remaining window height is
 * exhausted. Never force a dp height (or fillMaxHeight) for an input form:
 * that can clip an otherwise fitting field and cause needless scrolling. */
@Composable
internal fun DialogScrollColumn(
    spacing: Dp,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState),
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
