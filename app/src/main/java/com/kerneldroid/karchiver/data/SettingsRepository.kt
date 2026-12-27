package com.kerneldroid.karchiver.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "karchiver_settings")

enum class ThemeMode { SYSTEM, LIGHT, DARK, OLED }

enum class TypeFilter { ALL, FOLDERS, FILES }

const val DRAWER_TAB_TRASH = "trash"
const val DRAWER_TAB_HISTORY = "history"
const val DRAWER_TAB_PROCESSES = "processes"

val DEFAULT_DRAWER_TABS = listOf("home", "files", "recents", "history", "settings")

internal fun insertDrawerTab(current: List<String>, id: String): List<String> {
    val settingsIndex = current.indexOf("settings")
    val updated = current.toMutableList()
    if (settingsIndex >= 0) updated.add(settingsIndex, id) else updated.add(id)
    return updated
}

internal fun migrateDrawerTabs(historyEnabled: Boolean, trashEnabled: Boolean): List<String> {
    val tabs = mutableListOf("home", "files", "recents")
    if (historyEnabled) tabs.add(DRAWER_TAB_HISTORY)
    if (trashEnabled) tabs.add(DRAWER_TAB_TRASH)
    tabs.add("settings")
    return tabs
}

internal fun parseDrawerTabs(raw: String?): List<String> = raw
    ?.split('\n')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    ?: emptyList()

internal fun parseSearchHistory(raw: String?): List<String> = raw
    ?.split('\n')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    ?.take(SettingsRepository.MAX_SEARCH_HISTORY)
    ?: emptyList()

internal fun updateSearchHistory(
    current: List<String>,
    query: String,
    maxSize: Int = SettingsRepository.MAX_SEARCH_HISTORY
): List<String> {
    val trimmed = query.trim().replace('\n', ' ').replace('\r', ' ').trim()
    if (trimmed.isEmpty()) return current
    return (listOf(trimmed) + current.filterNot { it == trimmed }).take(maxSize)
}

data class AppSettings(
    val openLastFolder: Boolean = true,
    val hideHidden: Boolean = false,
    val lastPath: String? = null,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val seedColor: Long? = null,
    val defaultSort: SortBy = SortBy.NAME,
    val defaultTypeFilter: TypeFilter = TypeFilter.ALL,
    val defaultView: String = "list",
    val defaultAscending: Boolean = true,
    val foldersFirst: Boolean = true,
    val confirmDelete: Boolean = true,
    val barLifted: Boolean = true,
    val microAnimations: Boolean = true,
    val translucentFab: Boolean = false,
    val dimFabMenu: Boolean = true,
    val apkSvgPreviews: Boolean = true,
    val elevationMode: String = "off",
    val elevatedAndroidData: Boolean = true,
    val elevatedSystemPaths: Boolean = false,
    val elevatedWriteAccess: Boolean = true,
    val elevatedExcludeFromSearch: Boolean = false,
    val safAutoFallback: Boolean = true,
    val seeDevicesInUi: Boolean = false,
    val autoRefresh: Boolean = false,
    val equalShapes: Boolean = false,
    val copyPathQuotes: Boolean = false,
    val systemBrowsing: Boolean = false,
    val drawerTabs: List<String> = DEFAULT_DRAWER_TABS,
    val drawerGuideCompleted: Boolean = false,
    val betaDisclaimerAccepted: Boolean = false,
    val favoritesCollapsed: Boolean = false,
    val searchInContent: Boolean = false,
    val searchInArchives: Boolean = true,
    val searchCaseSensitive: Boolean = false,
    val searchMaxScanMb: Int = 5,
    val defaultCompressFormat: String = CompressFormat.ZIP.name,
    val zipCompressionLevel: Int = 6,
    val sevenZCompressionLevel: Int = 5,
    val tarGzCompressionLevel: Int = 6,
    val tarBz2CompressionLevel: Int = 6,
    val tarXzCompressionLevel: Int = 6,
    val tarZstCompressionLevel: Int = 3,
    val rarCompressionLevel: Int = 3,
    val quickIconSelect: Boolean = false,
    val useKarchiverTextDefault: Boolean = false,
    val saveIncomingArchives: Boolean = false,
    val lowSpaceZipEnabled: Boolean = false,
    val searchHistory: List<String> = emptyList(),
    val hideMissingHomeFolders: Boolean = false,
    val smartBrowserScroll: Boolean = true,
    val compactBrowserRows: Boolean = false,
    val dualMode: Boolean = false
) {
    val trashEnabled: Boolean get() = drawerTabs.contains(DRAWER_TAB_TRASH)
    val historyEnabled: Boolean get() = drawerTabs.contains(DRAWER_TAB_HISTORY)
    val hasAnyElevation: Boolean get() = elevationMode != "off"
    val elevatedScopes: ElevatedScopes
        get() = ElevatedScopes(
            androidData = elevatedAndroidData,
            systemPaths = elevatedSystemPaths,
            writeAccess = elevatedWriteAccess,
            excludeFromSearch = elevatedExcludeFromSearch
        )
}

fun AppSettings.defaultCompressFormatEnum(): CompressFormat =
    runCatching { CompressFormat.valueOf(defaultCompressFormat) }.getOrNull() ?: CompressFormat.ZIP

class SettingsRepository(private val appContext: Context) {

    companion object {
        const val MAX_RECENT_FOLDERS = 5
        const val MAX_SEARCH_HISTORY = 10
    }

    private object Keys {
        val OPEN_LAST_FOLDER = booleanPreferencesKey("open_last_folder")
        val DUAL_MODE = booleanPreferencesKey("dual_mode")
        val SMART_BROWSER_SCROLL = booleanPreferencesKey("smart_browser_scroll")
        val COMPACT_BROWSER_ROWS = booleanPreferencesKey("compact_browser_rows")
        val USE_KARCHIVER_TEXT_DEFAULT = booleanPreferencesKey("use_karchiver_text_default")
        val SAVE_INCOMING_ARCHIVES = booleanPreferencesKey("save_incoming_archives")
        val LOW_SPACE_ZIP_ENABLED = booleanPreferencesKey("low_space_zip_enabled")
        val HIDE_HIDDEN = booleanPreferencesKey("hide_hidden")
        val LAST_PATH = stringPreferencesKey("last_path")
        val RECENT_FOLDERS = stringPreferencesKey("recent_folders")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val SEED_COLOR = longPreferencesKey("seed_color")
        val DEFAULT_SORT = stringPreferencesKey("default_sort")
        val DEFAULT_TYPE_FILTER = stringPreferencesKey("default_type_filter")
        val DEFAULT_VIEW = stringPreferencesKey("default_view")
        val DEFAULT_ASCENDING = booleanPreferencesKey("default_ascending")
        val FOLDERS_FIRST = booleanPreferencesKey("folders_first")
        val CONFIRM_DELETE = booleanPreferencesKey("confirm_delete")
        val TRASH_ENABLED = booleanPreferencesKey("trash_enabled")
        val ELEVATION_MODE = stringPreferencesKey("elevation_mode")
        val NIGHTZUKU_ENABLED = booleanPreferencesKey("nightzuku_enabled")
        val ELEVATED_ANDROID_DATA = booleanPreferencesKey("elevated_android_data")
        val ELEVATED_SYSTEM_PATHS = booleanPreferencesKey("elevated_system_paths")
        val ELEVATED_WRITE_ACCESS = booleanPreferencesKey("elevated_write_access")
        val ELEVATED_EXCLUDE_FROM_SEARCH = booleanPreferencesKey("elevated_exclude_from_search")
        val BAR_LIFTED = booleanPreferencesKey("bar_lifted")
        val TRANSLUCENT_FAB = booleanPreferencesKey("translucent_fab")
        val DIM_FAB_MENU = booleanPreferencesKey("dim_fab_menu")
        val MICRO_ANIMATIONS = booleanPreferencesKey("micro_animations")
        val APK_SVG_PREVIEWS = booleanPreferencesKey("apk_svg_previews")
        val SAF_AUTO_FALLBACK = booleanPreferencesKey("saf_auto_fallback")
        val SEE_DEVICES_IN_UI = booleanPreferencesKey("see_devices_in_ui")
        val AUTO_REFRESH = booleanPreferencesKey("auto_refresh")
        val EQUAL_SHAPES = booleanPreferencesKey("equal_shapes")
        val COPY_PATH_QUOTES = booleanPreferencesKey("copy_path_quotes")
        val SYSTEM_BROWSING = booleanPreferencesKey("system_browsing")
        val HISTORY_ENABLED = booleanPreferencesKey("history_enabled")
        val DRAWER_TABS = stringPreferencesKey("drawer_tabs")
        val DRAWER_GUIDE_COMPLETED = booleanPreferencesKey("drawer_guide_completed")
        val BETA_DISCLAIMER_ACCEPTED = booleanPreferencesKey("beta_disclaimer_accepted")
        val FAVORITES_COLLAPSED = booleanPreferencesKey("favorites_collapsed")
        val HIDE_MISSING_HOME_FOLDERS = booleanPreferencesKey("hide_missing_home_folders")
        val SEARCH_IN_CONTENT = booleanPreferencesKey("search_in_content")
        val SEARCH_IN_ARCHIVES = booleanPreferencesKey("search_in_archives")
        val SEARCH_CASE_SENSITIVE = booleanPreferencesKey("search_case_sensitive")
        val SEARCH_MAX_SCAN_MB = intPreferencesKey("search_max_scan_mb")
        val DEFAULT_COMPRESS_FORMAT = stringPreferencesKey("default_compress_format")
        val ZIP_COMPRESSION_LEVEL = intPreferencesKey("zip_compression_level")
        val SEVENZ_COMPRESSION_LEVEL = intPreferencesKey("sevenz_compression_level")
        val TAR_GZ_COMPRESSION_LEVEL = intPreferencesKey("tar_gz_compression_level")
        val TAR_BZ2_COMPRESSION_LEVEL = intPreferencesKey("tar_bz2_compression_level")
        val TAR_XZ_COMPRESSION_LEVEL = intPreferencesKey("tar_xz_compression_level")
        val TAR_ZST_COMPRESSION_LEVEL = intPreferencesKey("tar_zst_compression_level")
        val RAR_COMPRESSION_LEVEL = intPreferencesKey("rar_compression_level")
        val FAVORITES = stringSetPreferencesKey("favorite_paths")
        val FAVORITE_ORDER = stringPreferencesKey("favorite_order")
        val QUICK_ICON_SELECT = booleanPreferencesKey("quick_icon_select")
        val SEARCH_HISTORY = stringPreferencesKey("search_history")
    }

    val favoriteOrder: Flow<List<String>> = appContext.dataStore.data.map { p ->
        favoriteOrderOf(p)
    }

    val favorites: Flow<Set<String>> = favoriteOrder.map { it.toSet() }

    suspend fun toggleFavorite(path: String): Boolean {
        var added = false
        appContext.dataStore.edit { p ->
            val current = favoriteOrderOf(p)
            added = !current.contains(path)
            p[Keys.FAVORITE_ORDER] = (if (added) current + path else current - path).joinToString("\n")
        }
        return added
    }

    suspend fun removeFavorite(path: String) = appContext.dataStore.edit { p ->
        p[Keys.FAVORITE_ORDER] = favoriteOrderOf(p).filter { it != path }.joinToString("\n")
    }

    suspend fun addFavorites(paths: Collection<String>): Int {
        var added = 0
        appContext.dataStore.edit { p ->
            val current = favoriteOrderOf(p)
            val existing = current.toSet()
            val toAdd = paths.filter { it.isNotBlank() && it !in existing }.distinct()
            added = toAdd.size
            if (toAdd.isNotEmpty()) {
                p[Keys.FAVORITE_ORDER] = (current + toAdd).joinToString("\n")
            }
        }
        return added
    }

    suspend fun removeFavorites(paths: Collection<String>): Int {
        val removeSet = paths.toSet()
        var removed = 0
        appContext.dataStore.edit { p ->
            val current = favoriteOrderOf(p)
            val remaining = current.filter { it !in removeSet }
            removed = current.size - remaining.size
            if (removed > 0) {
                p[Keys.FAVORITE_ORDER] = remaining.joinToString("\n")
            }
        }
        return removed
    }

    suspend fun invertFavorites(paths: Collection<String>): Pair<Int, Int> {
        val targets = paths.filter { it.isNotBlank() }.distinct()
        val targetSet = targets.toSet()
        var added = 0
        var removed = 0
        appContext.dataStore.edit { p ->
            val current = favoriteOrderOf(p)
            val existing = current.toSet()
            val toAdd = targets.filter { it !in existing }
            val remaining = current.filter { it !in targetSet }
            added = toAdd.size
            removed = current.size - remaining.size
            p[Keys.FAVORITE_ORDER] = (remaining + toAdd).joinToString("\n")
        }
        return added to removed
    }

    suspend fun setFavoriteOrder(paths: List<String>) = appContext.dataStore.edit { p ->
        p[Keys.FAVORITE_ORDER] = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
    }

    private fun favoriteOrderOf(p: Preferences): List<String> {
        p[Keys.FAVORITE_ORDER]?.let { raw ->
            return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        return p[Keys.FAVORITES]?.filter { it.isNotEmpty() }?.sorted() ?: emptyList()
    }

    val recentFolders: Flow<List<String>> = appContext.dataStore.data.map { p ->
        p[Keys.RECENT_FOLDERS]
            ?.split("\n")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
    }

    suspend fun pushRecentFolder(path: String) = appContext.dataStore.edit { p ->
        val updated = (listOf(path) + (p[Keys.RECENT_FOLDERS]
            ?.split("\n")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()))
            .distinct()
            .take(MAX_RECENT_FOLDERS)
        p[Keys.RECENT_FOLDERS] = updated.joinToString("\n")
    }

    val settings: Flow<AppSettings> = appContext.dataStore.data.map { p ->
        AppSettings(
            openLastFolder = p[Keys.OPEN_LAST_FOLDER] ?: true,
            dualMode = p[Keys.DUAL_MODE] ?: false,
            smartBrowserScroll = p[Keys.SMART_BROWSER_SCROLL] ?: true,
            compactBrowserRows = p[Keys.COMPACT_BROWSER_ROWS] ?: false,
            useKarchiverTextDefault = p[Keys.USE_KARCHIVER_TEXT_DEFAULT] ?: false,
            saveIncomingArchives = p[Keys.SAVE_INCOMING_ARCHIVES] ?: false,
            lowSpaceZipEnabled = p[Keys.LOW_SPACE_ZIP_ENABLED] ?: false,
            hideHidden = p[Keys.HIDE_HIDDEN] ?: false,
            lastPath = p[Keys.LAST_PATH],
            themeMode = p[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                ?: ThemeMode.SYSTEM,
            dynamicColor = p[Keys.DYNAMIC_COLOR] ?: true,
            seedColor = p[Keys.SEED_COLOR],
            defaultSort = p[Keys.DEFAULT_SORT]?.let { runCatching { SortBy.valueOf(it) }.getOrNull() }
                ?: SortBy.NAME,
            defaultTypeFilter = p[Keys.DEFAULT_TYPE_FILTER]?.let { runCatching { TypeFilter.valueOf(it) }.getOrNull() }
                ?: TypeFilter.ALL,
            defaultView = p[Keys.DEFAULT_VIEW] ?: "list",
            defaultAscending = p[Keys.DEFAULT_ASCENDING] ?: true,
            foldersFirst = p[Keys.FOLDERS_FIRST] ?: true,
            confirmDelete = p[Keys.CONFIRM_DELETE] ?: true,
            barLifted = p[Keys.BAR_LIFTED] ?: true,
            microAnimations = p[Keys.MICRO_ANIMATIONS] ?: true,
            translucentFab = p[Keys.TRANSLUCENT_FAB] ?: false,
            dimFabMenu = p[Keys.DIM_FAB_MENU] ?: true,
            apkSvgPreviews = p[Keys.APK_SVG_PREVIEWS] ?: true,
            elevationMode = run {
                val stored = p[Keys.ELEVATION_MODE] ?: "off"
                if (stored == "off" && p[Keys.NIGHTZUKU_ENABLED] == true) "nightzuku" else stored
            },
            elevatedAndroidData = p[Keys.ELEVATED_ANDROID_DATA] ?: true,
            elevatedSystemPaths = p[Keys.ELEVATED_SYSTEM_PATHS] ?: p[Keys.SYSTEM_BROWSING] ?: false,
            elevatedWriteAccess = p[Keys.ELEVATED_WRITE_ACCESS] ?: true,
            elevatedExcludeFromSearch = p[Keys.ELEVATED_EXCLUDE_FROM_SEARCH] ?: false,
            safAutoFallback = p[Keys.SAF_AUTO_FALLBACK] ?: true,
            seeDevicesInUi = p[Keys.SEE_DEVICES_IN_UI] ?: false,
            autoRefresh = p[Keys.AUTO_REFRESH] ?: false,
            equalShapes = p[Keys.EQUAL_SHAPES] ?: false,
            copyPathQuotes = p[Keys.COPY_PATH_QUOTES] ?: false,
            systemBrowsing = p[Keys.ELEVATED_SYSTEM_PATHS] ?: p[Keys.SYSTEM_BROWSING] ?: false,
            drawerTabs = parseDrawerTabs(p[Keys.DRAWER_TABS]).ifEmpty {
                migrateDrawerTabs(p[Keys.HISTORY_ENABLED] ?: true, p[Keys.TRASH_ENABLED] ?: false)
            },
            searchInContent = p[Keys.SEARCH_IN_CONTENT] ?: false,
            searchInArchives = p[Keys.SEARCH_IN_ARCHIVES] ?: true,
            searchCaseSensitive = p[Keys.SEARCH_CASE_SENSITIVE] ?: false,
            searchMaxScanMb = p[Keys.SEARCH_MAX_SCAN_MB] ?: 5,
            drawerGuideCompleted = p[Keys.DRAWER_GUIDE_COMPLETED] ?: false,
            betaDisclaimerAccepted = p[Keys.BETA_DISCLAIMER_ACCEPTED] ?: false,
            favoritesCollapsed = p[Keys.FAVORITES_COLLAPSED] ?: false,
            hideMissingHomeFolders = p[Keys.HIDE_MISSING_HOME_FOLDERS] ?: false,
            defaultCompressFormat = p[Keys.DEFAULT_COMPRESS_FORMAT] ?: CompressFormat.ZIP.name,
            zipCompressionLevel = p[Keys.ZIP_COMPRESSION_LEVEL] ?: 6,
            sevenZCompressionLevel = p[Keys.SEVENZ_COMPRESSION_LEVEL] ?: 5,
            tarGzCompressionLevel = p[Keys.TAR_GZ_COMPRESSION_LEVEL] ?: 6,
            tarBz2CompressionLevel = p[Keys.TAR_BZ2_COMPRESSION_LEVEL] ?: 6,
            tarXzCompressionLevel = p[Keys.TAR_XZ_COMPRESSION_LEVEL] ?: 6,
            tarZstCompressionLevel = p[Keys.TAR_ZST_COMPRESSION_LEVEL] ?: 3,
            rarCompressionLevel = p[Keys.RAR_COMPRESSION_LEVEL] ?: 3,
            quickIconSelect = p[Keys.QUICK_ICON_SELECT] ?: false,
            searchHistory = parseSearchHistory(p[Keys.SEARCH_HISTORY])
        )
    }

    suspend fun setCompactBrowserRows(value: Boolean) =
        appContext.dataStore.edit { it[Keys.COMPACT_BROWSER_ROWS] = value }

    suspend fun setDualMode(value: Boolean) =
        appContext.dataStore.edit { it[Keys.DUAL_MODE] = value }

    suspend fun setSmartBrowserScroll(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SMART_BROWSER_SCROLL] = value }

    suspend fun setOpenLastFolder(value: Boolean) =
        appContext.dataStore.edit { it[Keys.OPEN_LAST_FOLDER] = value }

    suspend fun setUseKarchiverTextDefault(value: Boolean) =
        appContext.dataStore.edit { it[Keys.USE_KARCHIVER_TEXT_DEFAULT] = value }

    suspend fun setSaveIncomingArchives(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SAVE_INCOMING_ARCHIVES] = value }

    suspend fun setLowSpaceZipEnabled(value: Boolean) =
        appContext.dataStore.edit { it[Keys.LOW_SPACE_ZIP_ENABLED] = value }

    suspend fun setHideHidden(value: Boolean) =
        appContext.dataStore.edit { it[Keys.HIDE_HIDDEN] = value }

    suspend fun setLastPath(value: String?) = appContext.dataStore.edit { p ->
        if (value == null) p.remove(Keys.LAST_PATH) else p[Keys.LAST_PATH] = value
    }

    suspend fun setThemeMode(value: ThemeMode) =
        appContext.dataStore.edit { it[Keys.THEME_MODE] = value.name }

    suspend fun setDynamicColor(value: Boolean) = appContext.dataStore.edit { p ->
        p[Keys.DYNAMIC_COLOR] = value
        if (value) p.remove(Keys.SEED_COLOR)
    }

    suspend fun setSeedColor(argb: Long) = appContext.dataStore.edit { p ->
        p[Keys.SEED_COLOR] = argb
        p[Keys.DYNAMIC_COLOR] = false
    }

    suspend fun setDefaultSort(value: SortBy) =
        appContext.dataStore.edit { it[Keys.DEFAULT_SORT] = value.name }

    suspend fun setDefaultTypeFilter(value: TypeFilter) =
        appContext.dataStore.edit { it[Keys.DEFAULT_TYPE_FILTER] = value.name }

    suspend fun setDefaultView(value: String) =
        appContext.dataStore.edit { it[Keys.DEFAULT_VIEW] = value }

    suspend fun setDefaultAscending(value: Boolean) =
        appContext.dataStore.edit { it[Keys.DEFAULT_ASCENDING] = value }

    suspend fun setFoldersFirst(value: Boolean) =
        appContext.dataStore.edit { it[Keys.FOLDERS_FIRST] = value }

    suspend fun setConfirmDelete(value: Boolean) =
        appContext.dataStore.edit { it[Keys.CONFIRM_DELETE] = value }

    suspend fun setDrawerTabs(ids: List<String>) = appContext.dataStore.edit { p ->
        p[Keys.DRAWER_TABS] = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
    }

    suspend fun resetAll(keepDrawerGuide: Boolean = false) = appContext.dataStore.edit { p ->
        p.clear()
        if (keepDrawerGuide) {
            p[Keys.DRAWER_GUIDE_COMPLETED] = true
        }
    }

    suspend fun setDrawerGuideCompleted(value: Boolean) = appContext.dataStore.edit {
        it[Keys.DRAWER_GUIDE_COMPLETED] = value
    }

    suspend fun setBetaDisclaimerAccepted(value: Boolean) = appContext.dataStore.edit {
        it[Keys.BETA_DISCLAIMER_ACCEPTED] = value
    }

    suspend fun setElevationMode(value: String) =
        appContext.dataStore.edit {
            it[Keys.ELEVATION_MODE] = value
            it.remove(Keys.NIGHTZUKU_ENABLED)
        }

    suspend fun setElevatedAndroidData(value: Boolean) =
        appContext.dataStore.edit { it[Keys.ELEVATED_ANDROID_DATA] = value }

    suspend fun setElevatedSystemPaths(value: Boolean) =
        appContext.dataStore.edit {
            it[Keys.ELEVATED_SYSTEM_PATHS] = value
            it[Keys.SYSTEM_BROWSING] = value
        }

    suspend fun setElevatedWriteAccess(value: Boolean) =
        appContext.dataStore.edit { it[Keys.ELEVATED_WRITE_ACCESS] = value }

    suspend fun setElevatedExcludeFromSearch(value: Boolean) =
        appContext.dataStore.edit { it[Keys.ELEVATED_EXCLUDE_FROM_SEARCH] = value }

    suspend fun setSafAutoFallback(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SAF_AUTO_FALLBACK] = value }

    suspend fun setSeeDevicesInUi(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SEE_DEVICES_IN_UI] = value }

    suspend fun setAutoRefresh(value: Boolean) =
        appContext.dataStore.edit { it[Keys.AUTO_REFRESH] = value }

    suspend fun setSystemBrowsing(value: Boolean) =
        appContext.dataStore.edit {
            it[Keys.SYSTEM_BROWSING] = value
            it[Keys.ELEVATED_SYSTEM_PATHS] = value
        }

    suspend fun setEqualShapes(value: Boolean) =
        appContext.dataStore.edit { it[Keys.EQUAL_SHAPES] = value }

    suspend fun setCopyPathQuotes(value: Boolean) =
        appContext.dataStore.edit { it[Keys.COPY_PATH_QUOTES] = value }

    suspend fun setSearchInContent(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SEARCH_IN_CONTENT] = value }

    suspend fun setSearchInArchives(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SEARCH_IN_ARCHIVES] = value }

    suspend fun setSearchCaseSensitive(value: Boolean) =
        appContext.dataStore.edit { it[Keys.SEARCH_CASE_SENSITIVE] = value }

    suspend fun setSearchMaxScanMb(value: Int) =
        appContext.dataStore.edit { it[Keys.SEARCH_MAX_SCAN_MB] = value }

    suspend fun setDefaultCompressFormat(value: CompressFormat) =
        appContext.dataStore.edit { it[Keys.DEFAULT_COMPRESS_FORMAT] = value.name }

    suspend fun setCompressionLevel(format: CompressFormat, level: Int) {
        val key = when (format) {
            CompressFormat.ZIP -> Keys.ZIP_COMPRESSION_LEVEL
            CompressFormat.SEVEN_Z -> Keys.SEVENZ_COMPRESSION_LEVEL
            CompressFormat.TAR -> return
            CompressFormat.TAR_GZ -> Keys.TAR_GZ_COMPRESSION_LEVEL
            CompressFormat.TAR_BZ2 -> Keys.TAR_BZ2_COMPRESSION_LEVEL
            CompressFormat.TAR_XZ -> Keys.TAR_XZ_COMPRESSION_LEVEL
            CompressFormat.TAR_ZST -> Keys.TAR_ZST_COMPRESSION_LEVEL
            CompressFormat.RAR -> Keys.RAR_COMPRESSION_LEVEL
        }
        val clamped = CompressionLevels.clamp(format, level)
        appContext.dataStore.edit { it[key] = clamped }
    }

    suspend fun hideMissingHomeFolderPrompts() {
        appContext.dataStore.edit { it[Keys.HIDE_MISSING_HOME_FOLDERS] = true }
    }

    suspend fun setFavoritesCollapsed(value: Boolean) =
        appContext.dataStore.edit { it[Keys.FAVORITES_COLLAPSED] = value }

    suspend fun setBarLifted(value: Boolean) = appContext.dataStore.edit { it[Keys.BAR_LIFTED] = value }

    suspend fun setTranslucentFab(value: Boolean) = appContext.dataStore.edit { it[Keys.TRANSLUCENT_FAB] = value }

    suspend fun setDimFabMenu(value: Boolean) = appContext.dataStore.edit { it[Keys.DIM_FAB_MENU] = value }

    suspend fun setMicroAnimations(value: Boolean) = appContext.dataStore.edit { it[Keys.MICRO_ANIMATIONS] = value }


    suspend fun setApkSvgPreviews(value: Boolean) = appContext.dataStore.edit { it[Keys.APK_SVG_PREVIEWS] = value }

    suspend fun setQuickIconSelect(value: Boolean) = appContext.dataStore.edit { it[Keys.QUICK_ICON_SELECT] = value }

    suspend fun addSearchHistory(query: String) = appContext.dataStore.edit { p ->
        val current = parseSearchHistory(p[Keys.SEARCH_HISTORY])
        val updated = updateSearchHistory(current, query)
        if (updated != current) {
            p[Keys.SEARCH_HISTORY] = updated.joinToString("\n")
        }
    }

    suspend fun clearSearchHistory() = appContext.dataStore.edit { p ->
        p.remove(Keys.SEARCH_HISTORY)
    }

}
