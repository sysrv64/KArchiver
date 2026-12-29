package com.kerneldroid.karchiver.data

import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsDefaultsTest {

    @Test
    fun deleteConfirmationAndQuotedPathsEnabledByDefault() {
        val defaults = AppSettings()
        assertTrue(defaults.confirmDelete)
        assertTrue(defaults.copyPathQuotes)
    }
}
