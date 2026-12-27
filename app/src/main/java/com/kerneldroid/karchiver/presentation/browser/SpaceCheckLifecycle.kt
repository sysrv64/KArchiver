package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/** Revalidate an open space pane after backgrounding, not on initial composition or a brief pause. */
@Composable
internal fun RefreshSpaceOnForeground(active: Boolean, onRefresh: () -> Unit) {
    var stopped by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stopped = active }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (stopped && active) onRefresh()
        stopped = false
    }
}
