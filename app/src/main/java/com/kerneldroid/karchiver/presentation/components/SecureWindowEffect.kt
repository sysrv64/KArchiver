package com.kerneldroid.karchiver.presentation.components

import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.kerneldroid.karchiver.data.findActivity
import java.util.WeakHashMap

/**
 * Main-thread reference counting for activity and dialog windows. An overlapping
 * dialog or an existing secure-window policy must not be cleared by a field's
 * disposal. The last release restores only the flag that this lease introduced.
 */
internal object SecureWindowLeases {
    private data class Lease(var count: Int, val wasSecure: Boolean)
    private val leases = WeakHashMap<Window, Lease>()
    private const val SECURE = WindowManager.LayoutParams.FLAG_SECURE

    fun acquire(window: Window) {
        val existing = leases[window]
        if (existing != null) {
            existing.count++
            return
        }
        val wasSecure = window.attributes.flags and SECURE != 0
        if (!wasSecure) window.addFlags(SECURE)
        leases[window] = Lease(1, wasSecure)
    }

    fun release(window: Window) {
        val lease = leases[window] ?: return
        if (--lease.count == 0) {
            leases.remove(window)
            if (!lease.wasSecure) window.clearFlags(SECURE)
        }
    }
}

/** Passwords and private archive views should not enter screenshots or Recents.
 * Scope this to the sensitive composition; the normal browser remains capturable. */
@Composable
internal fun SecureWindowEffect() {
    val activityWindow = LocalContext.current.findActivity()?.window
    val dialogWindow = dialogWindowFromView(LocalView.current)
    DisposableEffect(activityWindow, dialogWindow) {
        val windows = listOfNotNull(activityWindow, dialogWindow).distinct()
        windows.forEach(SecureWindowLeases::acquire)
        onDispose { windows.asReversed().forEach(SecureWindowLeases::release) }
    }
}
