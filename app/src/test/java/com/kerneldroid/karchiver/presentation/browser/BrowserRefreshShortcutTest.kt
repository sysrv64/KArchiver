package com.kerneldroid.karchiver.presentation.browser

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserRefreshShortcutTest {
    @Test fun refreshMatchesCtrlRAndUnmodifiedF5() {
        assertTrue(isBrowserRefreshShortcut(KeyEvent.KEYCODE_R, ctrl = true, otherModifiers = false))
        assertTrue(isBrowserRefreshShortcut(KeyEvent.KEYCODE_F5, ctrl = false, otherModifiers = false))
    }

    @Test fun typingAndOtherChordsPassThrough() {
        assertFalse(isBrowserRefreshShortcut(KeyEvent.KEYCODE_R, ctrl = false, otherModifiers = false))
        assertFalse(isBrowserRefreshShortcut(KeyEvent.KEYCODE_F5, ctrl = true, otherModifiers = false))
        assertFalse(isBrowserRefreshShortcut(KeyEvent.KEYCODE_R, ctrl = true, otherModifiers = true))
        assertFalse(isBrowserRefreshShortcut(KeyEvent.KEYCODE_F5, ctrl = false, otherModifiers = true))
        assertFalse(isBrowserRefreshShortcut(KeyEvent.KEYCODE_F, ctrl = true, otherModifiers = false))
    }
}
