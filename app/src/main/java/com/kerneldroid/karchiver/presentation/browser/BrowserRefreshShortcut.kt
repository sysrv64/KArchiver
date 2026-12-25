package com.kerneldroid.karchiver.presentation.browser

import android.view.KeyEvent

internal fun isBrowserRefreshShortcut(keyCode: Int, ctrl: Boolean, otherModifiers: Boolean): Boolean =
    !otherModifiers && when (keyCode) {
        KeyEvent.KEYCODE_R -> ctrl
        KeyEvent.KEYCODE_F5 -> !ctrl
        else -> false
    }
