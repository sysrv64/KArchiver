package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerTabsTest {

    @Test
    fun insertsBeforeSettings() {
        val result = insertDrawerTab(listOf("files", "home", "settings"), "recents")
        assertEquals(listOf("files", "home", "recents", "settings"), result)
    }

    @Test
    fun appendsWhenSettingsAbsent() {
        val result = insertDrawerTab(listOf("files", "home"), "recents")
        assertEquals(listOf("files", "home", "recents"), result)
    }

    @Test
    fun parseTrimsAndDeduplicates() {
        val parsed = parseDrawerTabs(" files \nhome\n\nfiles\nsettings ")
        assertEquals(listOf("files", "home", "settings"), parsed)
    }

    @Test
    fun parseHandlesNull() {
        assertTrue(parseDrawerTabs(null).isEmpty())
    }

    @Test
    fun defaultsContainHistoryAndRecentsWithoutTrash() {
        assertTrue(DEFAULT_DRAWER_TABS.contains("recents"))
        assertTrue(DEFAULT_DRAWER_TABS.contains(DRAWER_TAB_HISTORY))
        assertFalse(DEFAULT_DRAWER_TABS.contains(DRAWER_TAB_TRASH))
    }

    @Test
    fun processesTabIsHiddenByDefaultButParseable() {
        assertEquals("processes", DRAWER_TAB_PROCESSES)
        assertFalse(DEFAULT_DRAWER_TABS.contains(DRAWER_TAB_PROCESSES))
        assertEquals(
            listOf("files", "processes", "settings"),
            parseDrawerTabs("files\n${DRAWER_TAB_PROCESSES}\nsettings")
        )
    }

    @Test
    fun migrationKeepsHistoryAndTrashPreferences() {
        val tabs = migrateDrawerTabs(historyEnabled = true, trashEnabled = true)
        assertEquals(
            listOf("home", "files", "recents", "history", "trash", "settings"),
            tabs
        )
    }

    @Test
    fun migrationDropsDisabledTabs() {
        val tabs = migrateDrawerTabs(historyEnabled = false, trashEnabled = false)
        assertEquals(listOf("home", "files", "recents", "settings"), tabs)
    }

    @Test
    fun insertDrawerTabHandlesEmptyListSettingsFirstAndDoesNotMutateInput() {
        assertEquals(listOf("trash"), insertDrawerTab(emptyList(), "trash"))
        assertEquals(listOf("trash", "settings"), insertDrawerTab(listOf("settings"), "trash"))

        val original = listOf("files", "settings")
        val updated = insertDrawerTab(original, "history")
        assertEquals(listOf("files", "settings"), original)
        assertEquals(listOf("files", "history", "settings"), updated)
    }

    @Test
    fun parseDrawerTabsHandlesBlankOnlyAndCrlfWhilePreservingFirstOccurrenceOrder() {
        assertTrue(parseDrawerTabs("  \r\n\t  \n ").isEmpty())
        assertEquals(
            listOf("settings", "files", "trash"),
            parseDrawerTabs("settings\r\nfiles\r\nsettings\r\ntrash\r\nfiles")
        )
    }

    @Test
    fun createButtonAndMenuDimmingHaveIndependentDefaults() {
        val defaults = AppSettings()
        assertFalse(defaults.translucentFab)
        assertTrue(defaults.dimFabMenu)
        assertTrue(defaults.copy(translucentFab = true).dimFabMenu)
        assertFalse(defaults.copy(dimFabMenu = false).translucentFab)
    }

    @Test
    fun appSettingsDerivedFlagsReflectDrawerTabs() {
        val defaultSettings = AppSettings()
        assertTrue(defaultSettings.historyEnabled)
        assertFalse(defaultSettings.trashEnabled)

        val custom = AppSettings(drawerTabs = listOf("files", DRAWER_TAB_TRASH, "settings"))
        assertFalse(custom.historyEnabled)
        assertTrue(custom.trashEnabled)
    }
}
