package com.kerneldroid.karchiver.presentation.browser

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileMenuShortcutTest {
    @Test fun dedicatedMenuKeyAndShiftF10AreEquivalent() {
        assertTrue(isFileMenuShortcut(KeyEvent.KEYCODE_MENU, false, false))
        assertTrue(isFileMenuShortcut(KeyEvent.KEYCODE_F10, true, false))
    }

    @Test fun unrelatedKeysAndModifiedChordsPassThrough() {
        assertFalse(isFileMenuShortcut(KeyEvent.KEYCODE_F10, false, false))
        assertFalse(isFileMenuShortcut(KeyEvent.KEYCODE_MENU, true, false))
        assertFalse(isFileMenuShortcut(KeyEvent.KEYCODE_F10, true, true))
        assertFalse(isFileMenuShortcut(KeyEvent.KEYCODE_MENU, false, true))
        assertFalse(isFileMenuShortcut(KeyEvent.KEYCODE_ENTER, true, false))
    }
}
