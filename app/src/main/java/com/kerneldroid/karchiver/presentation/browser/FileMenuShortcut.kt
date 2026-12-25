package com.kerneldroid.karchiver.presentation.browser

import android.view.KeyEvent

/** Do not intercept function keys or modified commands owned by other shortcuts. */
internal fun isFileMenuShortcut(keyCode: Int, shift: Boolean, otherModifiers: Boolean): Boolean =
    !otherModifiers && when (keyCode) {
        KeyEvent.KEYCODE_MENU -> !shift
        KeyEvent.KEYCODE_F10 -> shift
        else -> false
    }
