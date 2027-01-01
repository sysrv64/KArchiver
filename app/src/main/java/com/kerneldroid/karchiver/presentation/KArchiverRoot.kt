@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.kerneldroid.karchiver.presentation
import com.kerneldroid.karchiver.data.bestEffort
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.foundation.layout.BoxWithConstraints
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.animation.core.snap

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import com.kerneldroid.karchiver.presentation.components.SymbolIcon
import com.kerneldroid.karchiver.presentation.components.Icon

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.QuarantinedLowSpaceJob
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.DEFAULT_DRAWER_TABS
import com.kerneldroid.karchiver.data.SettingsRepository
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.NightzukuEngine
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.RootStatus
import com.kerneldroid.karchiver.data.elevation.ShizukuEngine
import com.kerneldroid.karchiver.data.VolumeStats
import com.kerneldroid.karchiver.data.formatBytes
import com.kerneldroid.karchiver.data.history.HistoryEntry
import com.kerneldroid.karchiver.data.insertDrawerTab
import com.kerneldroid.karchiver.data.loadVolumeStats
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import com.kerneldroid.karchiver.presentation.browser.BrowserScreen
import com.kerneldroid.karchiver.presentation.browser.FavoriteDrawerIcon
import com.kerneldroid.karchiver.presentation.browser.LocalOpenElevation
import com.kerneldroid.karchiver.presentation.browser.LocalApkSvgPreviews
import com.kerneldroid.karchiver.presentation.browser.GlimpseReadAccess
import com.kerneldroid.karchiver.presentation.browser.LocalGlimpseReadAccess
import com.kerneldroid.karchiver.presentation.browser.LocalCompactBrowserRows
import com.kerneldroid.karchiver.presentation.browser.LocalQuickIconSelect
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.SearchSettings
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.presentation.components.rememberAdaptiveLayoutInfo
import com.kerneldroid.karchiver.presentation.components.CustomNavigationDrawerItem
import com.kerneldroid.karchiver.presentation.components.DrawerAnimatedGuideOverlay
import com.kerneldroid.karchiver.presentation.components.DrawerGuidePromptDialog
import com.kerneldroid.karchiver.presentation.components.ReorderableColumn
import com.kerneldroid.karchiver.presentation.history.HistoryScreen
import com.kerneldroid.karchiver.presentation.home.HomeScreen
import com.kerneldroid.karchiver.presentation.processes.ProcessesScreen
import com.kerneldroid.karchiver.presentation.recents.RecentsScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsAboutScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsAppearanceScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsArchivesScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsCategory
import com.kerneldroid.karchiver.presentation.settings.SettingsElevationScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsFilesScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsTwoPaneScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsSearchScreen
import com.kerneldroid.karchiver.presentation.settings.SettingsStorageScreen
import com.kerneldroid.karchiver.presentation.trash.TrashScreen
import android.widget.Toast
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object RootRoute {
    const val BROWSER = "browser"
    const val HOME = "home"
    const val HISTORY = "history"
    const val RECENTS = "recents"
    const val TRASH = "trash"
    const val SETTINGS = "settings"
    const val PROCESSES = "processes"
}

private val DrawerSheetWidth = 280.dp
private val DeviceUsageBarWidth = 168.dp
private val DrawerTabHeight = 56.dp
private val DrawerTabSpacing = 4.dp
// Keep the separator centered in a real gap between primary tab pills.
private val PrimaryDrawerSlotPadding = 2.dp

private enum class DrawerTab(
    val id: String,
    val route: String,
    val titleRes: Int,
    val icon: AppSymbol,
    val mandatory: Boolean = false
) {
    FILES("files", RootRoute.BROWSER, R.string.library_drawer_files, AppSymbols.Folder, mandatory = true),
    HOME("home", RootRoute.HOME, R.string.library_drawer_home, AppSymbols.Home),
    RECENTS("recents", RootRoute.RECENTS, R.string.library_drawer_recents, AppSymbols.Schedule),
    HISTORY("history", RootRoute.HISTORY, R.string.library_drawer_history, AppSymbols.Visibility),
    TRASH("trash", RootRoute.TRASH, R.string.library_drawer_trash, AppSymbols.Delete),
    PROCESSES("processes", RootRoute.PROCESSES, R.string.library_drawer_processes, AppSymbols.Memory),
    SETTINGS("settings", RootRoute.SETTINGS, R.string.library_drawer_settings, AppSymbols.Settings, mandatory = true);

    companion object {
        fun fromId(id: String): DrawerTab? = entries.firstOrNull { it.id == id }
    }
}


private fun normalizeDrawerTabs(order: List<String>): List<DrawerTab> {
    val parsed = order.mapNotNull { DrawerTab.fromId(it) }.toMutableList()
    if (parsed.none { it == DrawerTab.FILES }) parsed.add(0, DrawerTab.FILES)
    if (parsed.none { it == DrawerTab.SETTINGS }) parsed.add(DrawerTab.SETTINGS)
    return parsed
}

@Composable
private fun DrawerSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 28.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun DeviceDrawerRow(
    volume: AppVolume,
    usedBytes: Long?,
    totalBytes: Long?,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 28.dp, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                if (volume.isPrimary) AppSymbols.Smartphone
                else if (volume.kind == VolumeKind.USB) AppSymbols.Usb
                else AppSymbols.SdStorage,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = volume.label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (usedBytes != null && totalBytes != null && totalBytes > 0) {
            Text(
                text = stringResource(R.string.library_drawer_usage, formatBytes(usedBytes), formatBytes(totalBytes)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp)
            )
            LinearProgressIndicator(
                progress = { (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.width(DeviceUsageBarWidth).padding(top = 4.dp)
            )
        }
    }
}

@Composable
internal fun AppShell(
    incomingFile: File?,
    onIncomingHandled: () -> Unit,
    drawerTools: @Composable (BrowserViewModel, (String) -> Unit) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val settingsRepo = remember { SettingsRepository(context.applicationContext) }
    val settings by produceState<AppSettings?>(initialValue = null, settingsRepo) {
        settingsRepo.settings
            .map { it.copy(lastPath = null, searchHistory = emptyList()) }
            .distinctUntilChanged()
            .collect { value = it }
    }
    val vm: BrowserViewModel = viewModel()
    val browserState by vm.state.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val recents by settingsRepo.recentFolders.collectAsStateWithLifecycle(initialValue = emptyList())
    var ready by remember { mutableStateOf(false) }
    var historyPrimed by remember { mutableStateOf(false) }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val adaptive = rememberAdaptiveLayoutInfo()
    val drawerScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val backStack by navController.currentBackStackEntryAsState()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val activeTaskCount by vm.activeTaskCount.collectAsStateWithLifecycle()
    val progressTaskId by vm.progressTaskId.collectAsStateWithLifecycle()
    val storageVolumes by vm.volumes.collectAsStateWithLifecycle()
    val safGrants by vm.safGrants.collectAsStateWithLifecycle()
    val forcedSaf by vm.forcedSaf.collectAsStateWithLifecycle()
    val safAutoFallback by vm.safAutoFallback.collectAsStateWithLifecycle()
    val previewScopes = settings?.elevatedScopes ?: ElevatedPolicy.currentScopes()
    val previewShizuku by ShizukuEngine.status.collectAsStateWithLifecycle()
    val previewNightzuku by NightzukuEngine.status.collectAsStateWithLifecycle()
    val previewRoot by RootEngine.status.collectAsStateWithLifecycle()
    val previewBrokerReady = when (browserState.elevationMode) {
        "shizuku" -> previewShizuku == ShizukuEngine.ShizukuStatus.Ready
        "nightzuku" -> previewNightzuku == NightzukuEngine.NightzukuStatus.Ready
        "root" -> previewRoot == RootStatus.Available
        else -> false
    }
    // Both main and drawer are remembered movable content. Keep their capture
    // current when elevation, grants, or the listing revision changes.
    val glimpseAccess by rememberUpdatedState(remember(vm, browserState.elevationMode, previewScopes, safGrants,
        storageVolumes, forcedSaf, safAutoFallback, previewBrokerReady, browserState.opRevision) {
        GlimpseReadAccess(vm, browserState.elevationMode, previewScopes, safGrants,
            storageVolumes, forcedSaf, safAutoFallback, previewBrokerReady, browserState.opRevision)
    })
    val favoriteOrder by settingsRepo.favoriteOrder.collectAsStateWithLifecycle(initialValue = emptyList())
    // Match the main drawer's synchronous visual list: persisting a favorite
    // move must not briefly restore the old row positions after release.
    val drawerFavorites = remember { mutableStateListOf<String>().apply { addAll(favoriteOrder) } }
    LaunchedEffect(favoriteOrder) {
        if (drawerFavorites.toList() != favoriteOrder) {
            drawerFavorites.clear()
            drawerFavorites.addAll(favoriteOrder)
        }
    }

    val drawerOrder = settings?.drawerTabs ?: DEFAULT_DRAWER_TABS
    val storedTabs = remember(drawerOrder) { normalizeDrawerTabs(drawerOrder) }
    val drawerTabs = remember {
        mutableStateListOf<DrawerTab>().apply { addAll(storedTabs) }
    }
    LaunchedEffect(storedTabs) {
        val ids = storedTabs.map { it.id }
        if (drawerTabs.map { it.id } != ids) {
            drawerTabs.clear()
            drawerTabs.addAll(storedTabs)
        }
    }
    var tabMenuId by remember { mutableStateOf<String?>(null) }
    var emptyMenu by remember { mutableStateOf(false) }
    var restorePress by remember { mutableStateOf<Offset?>(null) }
    var externalSheetFile by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<File?>(null) }
    var moltRecoveryRequest by remember { mutableStateOf<PendingLowSpaceJob?>(null) }
    var moltSavedRecoveryRequest by remember { mutableStateOf<QuarantinedLowSpaceJob?>(null) }
    var showDrawerGuidePrompt by remember { mutableStateOf(false) }
    var showDrawerGuideOverlay by remember { mutableStateOf(false) }
    var lastGuideCompleted by remember { mutableStateOf<Boolean?>(null) }
    var demoDragIndex by remember { mutableIntStateOf(-1) }
    var demoDragOffsetPx by remember { mutableFloatStateOf(0f) }

    val showBetaDisclaimer = settings?.betaDisclaimerAccepted == false

    LaunchedEffect(settings?.drawerGuideCompleted, settings?.betaDisclaimerAccepted) {
        val current = settings ?: return@LaunchedEffect
        val completed = current.drawerGuideCompleted
        if (!current.betaDisclaimerAccepted) {
            showDrawerGuidePrompt = false
            return@LaunchedEffect
        }
        if (lastGuideCompleted != completed) {
            lastGuideCompleted = completed
            if (!completed && !showDrawerGuideOverlay) {
                showDrawerGuidePrompt = true
            }
        } else if (!completed && !showDrawerGuideOverlay) {
            showDrawerGuidePrompt = true
        }
    }

    LaunchedEffect(incomingFile, ready) {
        val file = incomingFile ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        val parent = withContext(Dispatchers.IO) {
            val inAppData = IncomingUriResolver.isInsideAppDataDir(file, context.dataDir)
            if (inAppData) null else file.parentFile?.takeIf { it.isDirectory }
        }
        if (parent != null) {
            vm.navigateTo(parent)
        }
        if (navController.currentDestination?.route != RootRoute.BROWSER) {
            navController.navigate(RootRoute.BROWSER) {
                popUpTo(navController.graph.startDestinationId) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
        // A new incoming file owns its own action surface, even when another
        // archive's preview was visible on this browser destination.
        if (vm.preview.value.file != null) vm.closePreview()
        externalSheetFile = file
        onIncomingHandled()
    }

    fun openDrawer() {
        drawerScope.launch { drawerState.open() }
    }

    fun selectDestination(route: String) {
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        if (backStack?.destination?.route != route) {
            navController.navigate(route) {
                popUpTo(navController.graph.startDestinationId) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
        drawerScope.launch { drawerState.close() }
    }

    fun openFavorite(path: String) {
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        drawerScope.launch {
            val target = File(path)
            val dir = withContext(Dispatchers.IO) {
                val candidate = when {
                    target.isDirectory -> target
                    target.exists() -> target.parentFile
                    else -> null
                }
                candidate?.takeIf { it.exists() }
            }
            if (dir != null) {
                vm.navigateTo(dir)
                selectDestination(RootRoute.BROWSER)
                return@launch
            }
            val elevatedActive = settings?.elevationMode?.let { it != "off" } == true
            if (elevatedActive && target.isAbsolute && vm.canNavigateTo(target)) {
                vm.navigateTo(target)
                selectDestination(RootRoute.BROWSER)
                return@launch
            }
            Toast.makeText(context, R.string.browser_access_reason_not_found, Toast.LENGTH_SHORT).show()
            drawerState.close()
        }
    }

    suspend fun openLibraryFileInFolder(file: File): Boolean {
        if (!vm.revealFileInFolder(file)) return false
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        navController.navigate(RootRoute.BROWSER) {
            popUpTo(navController.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
        return true
    }

    suspend fun openHistoryEntry(entry: HistoryEntry): Boolean {
        val file = File(entry.path)
        val dir = withContext(Dispatchers.IO) {
            val candidate = when {
                entry.isDirectory && file.isDirectory -> file
                file.exists() -> file.parentFile
                else -> null
            }
            candidate?.takeIf { it.isDirectory }
        }
        if (dir != null) {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            vm.navigateTo(dir)
            navController.navigate(RootRoute.BROWSER) {
                popUpTo(navController.graph.startDestinationId)
                launchSingleTop = true
            }
            return true
        }
        val elevatedActive = settings?.elevationMode?.let { it != "off" } == true
        if (elevatedActive && file.isAbsolute) {
            val targetDir = if (entry.isDirectory) file else file.parentFile
            if (targetDir != null && vm.canNavigateTo(targetDir)) {
                haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                vm.navigateTo(targetDir)
                navController.navigate(RootRoute.BROWSER) {
                    popUpTo(navController.graph.startDestinationId)
                    launchSingleTop = true
                }
                return true
            }
        }
        return false
    }

    LaunchedEffect(settings) {
        val s = settings ?: return@LaunchedEffect
        val savedLastPath = if (!ready && s.openLastFolder) {
            runCatching { settingsRepo.settings.first().lastPath }.getOrNull()
        } else {
            null
        }
        vm.initialize(
            initialPath = savedLastPath,
            hideHidden = s.hideHidden,
            sortBy = s.defaultSort,
            ascending = s.defaultAscending,
            viewMode = if (s.defaultView == "grid") ViewMode.GRID else ViewMode.LIST,
            foldersFirst = s.foldersFirst,
            elevationMode = s.elevationMode,
            appContext = context.applicationContext,
            safAutoFallback = s.safAutoFallback,
            systemBrowsing = s.elevatedSystemPaths,
            typeFilter = s.defaultTypeFilter
        )
        ElevatedPolicy.update(s.elevatedScopes)
        vm.syncSafPrefs(s.safAutoFallback)
        vm.setHideHidden(s.hideHidden)
        vm.setElevationMode(s.elevationMode)
        vm.setSystemBrowsing(s.elevatedSystemPaths)
        vm.setAutoRefresh(s.autoRefresh)
        vm.setHistoryEnabled(s.historyEnabled)
        vm.setTrashEnabled(s.trashEnabled)
        vm.setSearchSettings(
            SearchSettings(
                searchInContent = s.searchInContent,
                searchInArchives = s.searchInArchives,
                caseSensitive = s.searchCaseSensitive,
                maxScanMb = s.searchMaxScanMb
            )
        )
        ready = true
    }

    LaunchedEffect(settings?.elevationMode) {
        val mode = settings?.elevationMode ?: return@LaunchedEffect
        if (mode != "root") bestEffort { RootEngine.closeShell() }
        if (mode != "shizuku") bestEffort { ShizukuEngine.disconnect() }
        if (mode != "nightzuku") bestEffort { NightzukuEngine.disconnect() }
    }

    LaunchedEffect(
        settings?.defaultSort,
        settings?.defaultAscending,
        settings?.defaultView,
        settings?.foldersFirst,
        ready
    ) {
        val s = settings ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        vm.applyExplorerPrefs(
            s.defaultSort,
            s.defaultAscending,
            if (s.defaultView == "grid") ViewMode.GRID else ViewMode.LIST,
            s.foldersFirst
        )
    }

    LaunchedEffect(settings?.defaultTypeFilter, ready) {
        val s = settings ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        vm.applyDefaultTypeFilter(s.defaultTypeFilter)
    }

    var lastElevatedScopes by remember { mutableStateOf<Triple<Boolean, Boolean, Boolean>?>(null) }
    LaunchedEffect(
        settings?.elevatedAndroidData,
        settings?.elevatedSystemPaths,
        settings?.elevatedExcludeFromSearch,
        ready
    ) {
        val s = settings ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        val current = Triple(s.elevatedAndroidData, s.elevatedSystemPaths, s.elevatedExcludeFromSearch)
        val previous = lastElevatedScopes
        lastElevatedScopes = current
        if (previous != null && previous != current) {
            ElevatedPolicy.update(s.elevatedScopes)
            if (previous.first != current.first || previous.second != current.second) {
                vm.invalidateFolderSize()
                vm.setSystemBrowsing(s.elevatedSystemPaths)
            }
            vm.refresh()
        }
    }

    LaunchedEffect(Unit) {
        vm.setTempDir(context.cacheDir)
        vm.bindFavorites(settingsRepo)
    }

    LaunchedEffect(browserState.currentDir.absolutePath, ready) {
        if (ready) {
            val path = browserState.currentDir.absolutePath
            settingsRepo.setLastPath(path)
            if (historyPrimed) settingsRepo.pushRecentFolder(path)
            historyPrimed = true
        }
    }

    val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val drawerScrimColor = if (isDarkSurface) {
        Color.Black.copy(alpha = 0.6f)
    } else {
        DrawerDefaults.scrimColor
    }

    val drawerInnerContent = remember {
        movableContentOf<Boolean> { drawerVisible ->
                val shownIds = drawerTabs.map { it.id }.toSet()
                val restorable = DrawerTab.entries.filter { it.id !in shownIds && !it.mandatory }
                val drawerDensity = LocalDensity.current
                var drawerRootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                var emptyAreaCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                var drawerItemsHeightPx by remember { mutableIntStateOf(0) }
                val drawerTabRects = remember { mutableStateMapOf<Int, Rect>() }
                val drawerTouchRects = remember { mutableStateMapOf<Int, Rect>() }
                val drawerLabelRects = remember { mutableStateMapOf<Int, Rect>() }
                val drawerScroll = rememberScrollState()
                var emptyAreaRect by remember { mutableStateOf<Rect?>(null) }
                var demoFavorites by remember { mutableStateOf(false) }
                var guideCaptionHeightPx by remember { mutableIntStateOf(0) }
                var demoFavoritesCollapsed by remember { mutableStateOf(false) }
                var demoFavoriteDragIndex by remember { mutableIntStateOf(-1) }
                var demoFavoriteDragOffset by remember { mutableFloatStateOf(0f) }
                var favoriteToggleRect by remember { mutableStateOf<Rect?>(null) }
                val favoriteRowRects = remember { mutableStateMapOf<Int, Rect>() }
                val displayedFavorites = if (demoFavorites) listOf("Download", "Documents") else drawerFavorites.toList()
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { drawerRootCoords = it }
                ) {
                    val emptyAreaHeight = with(drawerDensity) {
                        (maxHeight - drawerItemsHeightPx.toDp()).coerceAtLeast(96.dp)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(drawerScroll)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .onSizeChanged { drawerItemsHeightPx = it.height }
                        ) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.padding(horizontal = 28.dp, vertical = 16.dp)
                        )
                        if (ready) drawerTools(vm, ::selectDestination)
                        ReorderableColumn(
                            items = drawerTabs,
                            itemKey = { it.id },
                            itemHeight = DrawerTabHeight,
                            itemSpacing = DrawerTabSpacing + PrimaryDrawerSlotPadding * 2,
                            onMove = { from, to ->
                                if (from in drawerTabs.indices && to in drawerTabs.indices) {
                                    val moved = drawerTabs.removeAt(from)
                                    drawerTabs.add(to, moved)
                                    drawerScope.launch { settingsRepo.setDrawerTabs(drawerTabs.map { it.id }) }
                                }
                            },
                            onDragMoveStarted = { tabMenuId = null },
                            onItemLongPress = { tab -> tabMenuId = tab.id },
                            demoDragIndex = demoDragIndex,
                            demoDragOffsetPx = demoDragOffsetPx
                        ) { tab, tabIndex, _ ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned { coords ->
                                        val root = drawerRootCoords
                                        if (root != null && root.isAttached && coords.isAttached) {
                                            drawerTabRects[tabIndex] = root.localBoundingBoxOf(coords, clipBounds = false)
                                        }
                                    }
                            ) {
                            if (tab == DrawerTab.SETTINGS && tabIndex > 0) {
                                HorizontalDivider(Modifier.padding(horizontal = 28.dp))
                            }
                            DrawerTabRow(
                                tab = tab,
                                modifier = Modifier.padding(vertical = PrimaryDrawerSlotPadding),
                                selected = backStack?.destination?.route == tab.route ||
                                    (tab == DrawerTab.SETTINGS && backStack?.destination?.route?.startsWith("${RootRoute.SETTINGS}/") == true),
                                onSelected = { selectDestination(tab.route) },
                                onLongClick = null,
                                onTouchBounds = { coords ->
                                    val root = drawerRootCoords
                                    if (root != null && root.isAttached && coords.isAttached) {
                                        drawerTouchRects[tabIndex] = root.localBoundingBoxOf(coords, clipBounds = false)
                                    }
                                },
                                onLabelBounds = { coords ->
                                    val root = drawerRootCoords
                                    if (root != null && root.isAttached && coords.isAttached) {
                                        drawerLabelRects[tabIndex] = root.localBoundingBoxOf(coords, clipBounds = false)
                                    }
                                },
                                menuExpanded = tabMenuId == tab.id,
                                onMenuDismiss = { tabMenuId = null },
                                onRemove = {
                                    tabMenuId = null
                                    if (!showDrawerGuideOverlay) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        drawerTabs.removeAll { it.id == tab.id }
                                        drawerScope.launch { settingsRepo.setDrawerTabs(drawerTabs.map { it.id }) }
                                    }
                                }
                            )
                            }
                        }
                    if (displayedFavorites.isNotEmpty()) {
                        val microAnimations = LocalMicroAnimationsEnabled.current
                        val favoritesCollapsed = if (demoFavorites) demoFavoritesCollapsed else settings?.favoritesCollapsed == true
                        var favBadgeArrow by remember { mutableStateOf<Boolean?>(null) }
                        var favBadgeJob by remember { mutableStateOf<Job?>(null) }
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(
                                    top = 10.dp,
                                    bottom = if (favoritesCollapsed) 10.dp else 6.dp
                                )
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp)
                                ) {
                                    SymbolIcon(
                                        symbol = AppSymbols.Star,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        filled = true,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.library_drawer_favorites),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .onGloballyPositioned { coords ->
                                                val root = drawerRootCoords
                                                if (root != null && root.isAttached && coords.isAttached) {
                                                    favoriteToggleRect = root.localBoundingBoxOf(coords, clipBounds = false)
                                                }
                                            }
                                            .clip(CircleShape)
                                            .clickable {
                                                if (showDrawerGuideOverlay) return@clickable
                                                val nextCollapsed = !favoritesCollapsed
                                                haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                                drawerScope.launch { settingsRepo.setFavoritesCollapsed(nextCollapsed) }
                                                favBadgeJob?.cancel()
                                                if (microAnimations) {
                                                    favBadgeJob = drawerScope.launch {
                                                        favBadgeArrow = nextCollapsed
                                                        delay(480L)
                                                        favBadgeArrow = null
                                                    }
                                                } else {
                                                    favBadgeArrow = null
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        AnimatedContent(
                                            targetState = favBadgeArrow,
                                            transitionSpec = {
                                                if (microAnimations) {
                                                    (fadeIn(tween(180)) + scaleIn(initialScale = 0.75f, animationSpec = tween(200))) togetherWith
                                                        (fadeOut(tween(150)) + scaleOut(targetScale = 0.75f, animationSpec = tween(160)))
                                                } else {
                                                    fadeIn(snap()) togetherWith fadeOut(snap())
                                                }
                                            },
                                            label = "favoritesCountArrowMorph"
                                        ) { arrowUp ->
                                            when (arrowUp) {
                                                null -> Text(
                                                    text = displayedFavorites.size.toString(),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                true -> Icon(
                                                    imageVector = AppSymbols.KeyboardArrowUp,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                false -> Icon(
                                                    imageVector = AppSymbols.KeyboardArrowUp,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp).rotate(180f)
                                                )
                                            }
                                        }
                                    }
                                }
                                AnimatedVisibility(
                                    visible = !favoritesCollapsed,
                                    enter = if (microAnimations) {
                                        expandVertically(
                                            animationSpec = spring(
                                                dampingRatio = 0.88f,
                                                stiffness = 520f
                                            )
                                        ) + fadeIn(tween(140))
                                    } else {
                                        expandVertically(animationSpec = snap()) + fadeIn(snap())
                                    },
                                    exit = if (microAnimations) {
                                        shrinkVertically(
                                            animationSpec = spring(
                                                dampingRatio = 0.88f,
                                                stiffness = 520f
                                            )
                                        ) + fadeOut(tween(110))
                                    } else {
                                        shrinkVertically(animationSpec = snap()) + fadeOut(snap())
                                    }
                                ) {
                                    // A protected folder may be known from the current authorized listing
                                    // even though the app process cannot stat its path. Never elevate for icons.
                                    var resumeRevision by remember { mutableIntStateOf(0) }
                                    if (drawerVisible) {
                                        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeRevision++ }
                                    }
                                    val visibleItems = if (drawerVisible && !demoFavorites) browserState.items else emptyList()
                                    val listedFolders by produceState(emptySet<String>(), visibleItems, displayedFavorites) {
                                        value = withContext(Dispatchers.Default) {
                                            val wanted = displayedFavorites.toHashSet()
                                            visibleItems.asSequence().filter { it.isDirectory }
                                                .map { it.file.absolutePath }.filter { it in wanted }.take(wanted.size).toSet()
                                        }
                                    }
                                    Column {
                                        Spacer(Modifier.height(4.dp))
                                        ReorderableColumn(
                                            items = displayedFavorites,
                                            itemKey = { it },
                                            itemHeight = DrawerTabHeight,
                                            itemSpacing = DrawerTabSpacing,
                                            demoDragIndex = demoFavoriteDragIndex,
                                            demoDragOffsetPx = demoFavoriteDragOffset,
                                            onMove = { from, to ->
                                                if (!showDrawerGuideOverlay && from in drawerFavorites.indices && to in drawerFavorites.indices) {
                                                    drawerFavorites.add(to, drawerFavorites.removeAt(from))
                                                    val moved = drawerFavorites.toList()
                                                    drawerScope.launch { settingsRepo.setFavoriteOrder(moved) }
                                                }
                                            }
                                        ) { path, index, _ ->
                                            val name = if (demoFavorites) {
                                                stringResource(if (index == 0) R.string.library_home_downloads else R.string.library_home_documents)
                                            } else File(path).name.ifEmpty { path }
                                            CustomNavigationDrawerItem(
                                                selected = false,
                                                onSelected = { if (!showDrawerGuideOverlay) openFavorite(path) },
                                                icon = AppSymbols.InsertDriveFile,
                                                leadingContent = { tint ->
                                                    CompositionLocalProvider(
                                                        LocalApkSvgPreviews provides (settings?.apkSvgPreviews != false),
                                                        LocalGlimpseReadAccess provides glimpseAccess
                                                    ) {
                                                        FavoriteDrawerIcon(
                                                            path = path, tint = tint, demoFolder = demoFavorites,
                                                            visible = drawerVisible, revision = browserState.opRevision,
                                                            resumeRevision = resumeRevision, knownDirectory = path in listedFolders ||
                                                                (path == browserState.currentDir.absolutePath && browserState.accessIssue == null)
                                                        )
                                                    }
                                                },
                                                text = name,
                                                modifier = Modifier.onGloballyPositioned { coords ->
                                                    val root = drawerRootCoords
                                                    if (root != null && root.isAttached && coords.isAttached) {
                                                        favoriteRowRects[index] = root.localBoundingBoxOf(coords, clipBounds = false)
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (settings?.seeDevicesInUi == true && storageVolumes.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp))
                        DrawerSectionLabel(stringResource(R.string.library_drawer_devices))
                        val stats by produceState(initialValue = emptyMap<String, VolumeStats>(), storageVolumes) {
                            value = withContext(Dispatchers.IO) { loadVolumeStats(context).associateBy { it.path } }
                        }
                        storageVolumes.forEach { v ->
                            val stat = stats[v.root.absolutePath]
                            DeviceDrawerRow(
                                volume = v,
                                usedBytes = stat?.usedBytes,
                                totalBytes = stat?.totalBytes,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                    vm.switchVolume(v)
                                    selectDestination(RootRoute.BROWSER)
                                }
                            )
                        }
                    }
                        }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(emptyAreaHeight)
                            .navigationBarsPadding()
                            .onGloballyPositioned { coords ->
                                emptyAreaCoords = coords
                                val root = drawerRootCoords
                                if (root != null && root.isAttached && coords.isAttached) {
                                    emptyAreaRect = root.localBoundingBoxOf(coords, clipBounds = false)
                                }
                            }
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onLongPress = { offset ->
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        val root = drawerRootCoords
                                        val area = emptyAreaCoords
                                        restorePress = if (root != null && area != null && root.isAttached && area.isAttached) {
                                            root.localPositionOf(area, offset)
                                        } else {
                                            offset
                                        }
                                        emptyMenu = true
                                    }
                                )
                            }
                    )
                    if (showDrawerGuideOverlay) {
                        Spacer(Modifier.height(with(drawerDensity) { guideCaptionHeightPx.toDp() }))
                    }
                    }
                    if (showDrawerGuideOverlay) {
                        val demoIndex = drawerTabs.indexOfFirst { !it.mandatory }.coerceAtLeast(0)
                        val demoTab = drawerTabs.getOrNull(demoIndex)
                        val adjacentIndex = if (demoIndex < drawerTabs.lastIndex) demoIndex + 1 else demoIndex - 1
                        DrawerAnimatedGuideOverlay(
                            targetTabIndex = demoIndex,
                            targetTabRect = drawerTabRects[demoIndex],
                            targetTouchRect = drawerTouchRects[demoIndex],
                            targetLabelRect = drawerLabelRects[demoIndex],
                            nextTabRect = drawerTabRects[adjacentIndex],
                            emptyAreaRect = emptyAreaRect,
                            onDemoDragUpdate = { idx, offset ->
                                demoDragIndex = idx
                                demoDragOffsetPx = offset
                            },
                            onDemoShowRemoveMenu = { show ->
                                tabMenuId = if (show) demoTab?.id else null
                            },
                            onDemoShowAddMenu = { offset ->
                                if (offset != null) {
                                    restorePress = offset
                                    emptyMenu = true
                                } else {
                                    emptyMenu = false
                                    restorePress = null
                                }
                            },
                            onRevealEmptyArea = { drawerScroll.animateScrollTo(drawerScroll.maxValue) },
                            onCaptionHeightChanged = { guideCaptionHeightPx = it },
                            canRestoreTabs = restorable.isNotEmpty(),
                            favoriteToggleRect = favoriteToggleRect,
                            favoriteRowRect = favoriteRowRects[0],
                            nextFavoriteRowRect = favoriteRowRects[1],
                            onShowFavoriteDemo = { demoFavorites = it },
                            onDemoFavoriteCollapsed = { demoFavoritesCollapsed = it },
                            onDemoFavoriteDrag = { index, offset ->
                                demoFavoriteDragIndex = index
                                demoFavoriteDragOffset = offset
                            },
                            onRevealFavorites = {
                                favoriteToggleRect?.let { rect ->
                                    val margin = with(drawerDensity) { 32.dp.toPx() }
                                    val target = (drawerScroll.value + rect.top - margin).roundToInt()
                                    drawerScroll.animateScrollTo(target.coerceIn(0, drawerScroll.maxValue))
                                }
                            },
                            onFinished = {
                                demoDragIndex = -1
                                demoDragOffsetPx = 0f
                                tabMenuId = null
                                emptyMenu = false
                                restorePress = null
                                demoFavorites = false
                                demoFavoriteDragIndex = -1
                                demoFavoriteDragOffset = 0f
                                showDrawerGuideOverlay = false
                                drawerScope.launch {
                                    drawerScroll.scrollTo(0)
                                    if (!adaptive.isExpanded) drawerState.close()
                                }
                            }
                        )
                    }
                    restorePress?.let { press ->
                        Box(
                            modifier = Modifier.offset {
                                IntOffset(press.x.roundToInt(), press.y.roundToInt())
                            }
                        ) {
                            DropdownMenuPopup(
                                expanded = emptyMenu,
                                onDismissRequest = {
                                    emptyMenu = false
                                    restorePress = null
                                }
                            ) {
                                DropdownMenuGroup(
                                    shapes = MenuDefaults.groupShape(index = 0, count = 1)
                                ) {
                                    if (restorable.isEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.library_drawer_all_tabs_shown)) },
                                            enabled = false,
                                            onClick = {}
                                        )
                                    }
                                    restorable.forEach { tab ->
                                        val addTitle = stringResource(tab.titleRes)
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.library_drawer_add_tab, addTitle)) },
                                            trailingIcon = { Icon(tab.icon, null, Modifier.size(20.dp)) },
                                            onClick = {
                                                emptyMenu = false
                                                restorePress = null
                                                haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                                                if (!showDrawerGuideOverlay && drawerTabs.none { it.id == tab.id }) {
                                                    val ids = insertDrawerTab(drawerTabs.map { it.id }, tab.id)
                                                    drawerTabs.clear()
                                                    drawerTabs.addAll(ids.mapNotNull { DrawerTab.fromId(it) })
                                                    drawerScope.launch { settingsRepo.setDrawerTabs(ids) }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
        }
    }
    val mainScaffoldContent = remember {
        movableContentOf<Boolean> { isExpanded ->
        // Elevated bar is part of the app chrome, not a persisted preference.
        val currentBarLifted = true
        val activeRoute = backStack?.destination?.route
    CompositionLocalProvider(
        LocalOpenElevation provides { key: String ->
            navController.navigate("${SettingsCategory.ELEVATION.route}?highlightKey=$key") {
                launchSingleTop = true
            }
        },
        LocalQuoteCopyPath provides (settings?.copyPathQuotes != false),
        LocalApkSvgPreviews provides (settings?.apkSvgPreviews != false),
        LocalGlimpseReadAccess provides glimpseAccess,
        LocalQuickIconSelect provides (settings?.quickIconSelect == true),
        LocalCompactBrowserRows provides (settings?.compactBrowserRows == true),
        com.kerneldroid.karchiver.presentation.components.LocalTranslucentFab provides (settings?.translucentFab == true)
    ) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
    NavHost(
        navController = navController,
        startDestination = RootRoute.BROWSER,
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
        enterTransition = {
            slideInHorizontally(
                initialOffsetX = { (it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeIn(animationSpec = KArchiverMotion.fadeSpring)
        },
        exitTransition = {
            slideOutHorizontally(
                targetOffsetX = { -(it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeOut(animationSpec = KArchiverMotion.fadeSpring)
        },
        popEnterTransition = {
            slideInHorizontally(
                initialOffsetX = { -(it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeIn(animationSpec = KArchiverMotion.fadeSpring)
        },
        popExitTransition = {
            slideOutHorizontally(
                targetOffsetX = { (it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeOut(animationSpec = KArchiverMotion.fadeSpring)
        },
        predictivePopEnterTransition = {
            slideInHorizontally(
                initialOffsetX = { -(it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeIn(animationSpec = KArchiverMotion.fadeSpring)
        },
        predictivePopExitTransition = {
            slideOutHorizontally(
                targetOffsetX = { (it * KArchiverMotion.WIDTH_FRACTION).toInt() },
                animationSpec = KArchiverMotion.spatialSpring
            ) + fadeOut(animationSpec = KArchiverMotion.fadeSpring)
        }
    ) {
        composable(RootRoute.BROWSER) {
            BrowserScreen(
                vm = vm,
                confirmDelete = settings?.confirmDelete != false,
                autoRefresh = settings?.autoRefresh == true,
                translucentFab = settings?.translucentFab == true,
                equalShapes = settings?.equalShapes == true,
                saveIncomingArchives = settings?.saveIncomingArchives == true,
                smartBrowserScroll = settings?.smartBrowserScroll != false,
                dualMode = settings?.dualMode == true,
                externalFile = externalSheetFile,
                onExternalHandled = { externalSheetFile = null },
                moltRecoveryRequest = moltRecoveryRequest,
                moltSavedRecoveryRequest = moltSavedRecoveryRequest,
                onMoltRecoveryHandled = {
                    moltRecoveryRequest = null
                    moltSavedRecoveryRequest = null
                },
                barLifted = currentBarLifted,

                showMenuButton = !isExpanded,
                onOpenDrawer = ::openDrawer
            )
        }
        composable(RootRoute.HOME) {
            HomeScreen(
                onOpenPath = { path ->
                    vm.navigateTo(File(path))
                    navController.navigate(RootRoute.BROWSER) {
                        popUpTo(navController.graph.startDestinationId)
                        launchSingleTop = true
                    }
                },
                onOpenDrawer = ::openDrawer,
                onBack = { navController.popBackStack() },
                recentFolders = recents,
                appVolumes = storageVolumes,
                hideMissingHomeFolders = settings?.hideMissingHomeFolders,
                onHideMissingHomeFolders = { drawerScope.launch { settingsRepo.hideMissingHomeFolderPrompts() } },
                historyEnabled = settings?.historyEnabled != false,
                onOpenHistory = { navController.navigate(RootRoute.HISTORY) },
                barLifted = currentBarLifted,

                showMenuButton = !isExpanded
            )
        }
        composable(RootRoute.HISTORY) {
            HistoryScreen(
                onBack = { navController.popBackStack() },
                onOpenEntry = ::openHistoryEntry,
                onOpenInFolder = ::openLibraryFileInFolder,
                viewMode = browserState.viewMode,
                typeFilter = browserState.typeFilter,
                hideHidden = browserState.hideHidden,
                equalShapes = settings?.equalShapes == true,
                barLifted = currentBarLifted,
            )
        }
        composable(RootRoute.TRASH) {
            TrashScreen(
                onBack = { navController.popBackStack() },
                onOpenInFolder = ::openLibraryFileInFolder,
                elevationMode = settings?.elevationMode ?: "off",
                viewMode = browserState.viewMode,
                typeFilter = browserState.typeFilter,
                hideHidden = browserState.hideHidden,
                equalShapes = settings?.equalShapes == true,
                barLifted = currentBarLifted,
            )
        }
        composable(RootRoute.RECENTS) {
            RecentsScreen(
                vm = vm,
                onBack = { navController.popBackStack() },
                onOpenInFolder = ::openLibraryFileInFolder,
                onOpenBrowser = {
                    navController.navigate(RootRoute.BROWSER) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                equalShapes = settings?.equalShapes == true,
                barLifted = currentBarLifted,
            )
        }
        composable(RootRoute.PROCESSES) {
            ProcessesScreen(
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,
                onOpenMoltRecovery = { job ->
                    // Open the recorded source directly; its parent can require a
                    // persisted SAF/elevated grant and need not be browsable here.
                    moltRecoveryRequest = job
                    moltSavedRecoveryRequest = null
                    navController.navigate(RootRoute.BROWSER) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onOpenSavedMoltRecovery = { saved ->
                    moltRecoveryRequest = null
                    moltSavedRecoveryRequest = saved
                    navController.navigate(RootRoute.BROWSER) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            )
        }
        composable(RootRoute.SETTINGS) {
            if (isExpanded) {
                SettingsTwoPaneScreen(
                    settings = settings ?: AppSettings(),
                    repo = settingsRepo,
                    safAutoFallback = safAutoFallback,
                    onSetSafAutoFallback = { value ->
                        drawerScope.launch {
                            settingsRepo.setSafAutoFallback(value)
                            vm.syncSafPrefs(value)
                        }
                    },
                    safGrants = safGrants,
                    storageVolumes = storageVolumes,
                    forcedSaf = forcedSaf,
                    onForgetGrant = vm::forgetGrant,
                    onSetForceSaf = vm::setForceSaf,
                    onGrantPicked = { uri, volumeId ->
                        drawerScope.launch { vm.onTreeGranted(uri, volumeId) }
                    },
                    onBack = { navController.popBackStack() },
                    barLifted = currentBarLifted,

                    onClearBrowserSession = vm::clearSessionState
                )
            } else {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpen = { category -> navController.navigate(category.route) },
                    barLifted = currentBarLifted,

                )
            }
        }
        composable(SettingsCategory.APPEARANCE.route) {
            SettingsAppearanceScreen(
                settings = settings ?: AppSettings(),
                repo = settingsRepo,
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(SettingsCategory.FILES.route) {
            SettingsFilesScreen(
                settings = settings ?: AppSettings(),
                repo = settingsRepo,
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(SettingsCategory.SEARCH.route) {
            SettingsSearchScreen(
                settings = settings ?: AppSettings(),
                repo = settingsRepo,
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(SettingsCategory.STORAGE.route) {
            SettingsStorageScreen(
                safAutoFallback = safAutoFallback,
                onSetSafAutoFallback = { value ->
                    drawerScope.launch {
                        settingsRepo.setSafAutoFallback(value)
                        vm.syncSafPrefs(value)
                    }
                },
                safGrants = safGrants,
                storageVolumes = storageVolumes,
                forcedSaf = forcedSaf,
                onForgetGrant = vm::forgetGrant,
                onSetForceSaf = vm::setForceSaf,
                onGrantPicked = { uri, volumeId ->
                    drawerScope.launch { vm.onTreeGranted(uri, volumeId) }
                },
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(
            "${SettingsCategory.ELEVATION.route}?highlightKey={highlightKey}",
            arguments = listOf(androidx.navigation.navArgument("highlightKey") {
                type = androidx.navigation.NavType.StringType
                nullable = true
                defaultValue = null
            })
        ) { entry ->
            SettingsElevationScreen(
                highlightKey = entry.arguments?.getString("highlightKey"),
                settings = settings ?: AppSettings(),
                repo = settingsRepo,
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(SettingsCategory.ARCHIVES.route) {
            SettingsArchivesScreen(
                settings = settings ?: AppSettings(),
                repo = settingsRepo,
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

            )
        }
        composable(SettingsCategory.ABOUT.route) {
            SettingsAboutScreen(
                onBack = { navController.popBackStack() },
                barLifted = currentBarLifted,

                onClearBrowserSession = vm::clearSessionState
            )
        }
    }
    if (showBetaDisclaimer) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            icon = { Icon(AppSymbols.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.beta_disclaimer_title)) },
            text = { Text(stringResource(R.string.beta_disclaimer_message)) },
            confirmButton = {
                Button(onClick = {
                    drawerScope.launch { settingsRepo.setBetaDisclaimerAccepted(true) }
                }) {
                    Text(stringResource(R.string.beta_disclaimer_accept))
                }
            }
        )
    } else if (showDrawerGuidePrompt) {
        DrawerGuidePromptDialog(
            onStartGuide = {
                showDrawerGuidePrompt = false
                showDrawerGuideOverlay = true
                drawerScope.launch {
                    settingsRepo.setDrawerGuideCompleted(true)
                    if (!adaptive.isExpanded) drawerState.open()
                }
            },
            onSkip = {
                showDrawerGuidePrompt = false
                drawerScope.launch { settingsRepo.setDrawerGuideCompleted(true) }
            }
        )
    }
    if (activeTaskCount > 0 && progressTaskId == null && activeRoute != RootRoute.BROWSER) {
        val op = tasks.firstOrNull { it.isActive }
        if (op != null) {
            val fraction = op.fraction
            Surface(
                onClick = {
                    navController.navigate(RootRoute.BROWSER) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                    vm.showProgressDialog()
                },
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 4.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 16.dp, bottom = 16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (fraction != null) {
                        CircularProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = stringResource(R.string.library_progress_status, op.title, (fraction * 100).toInt()),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp)
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = op.title,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp)
                        )
                    }
                }
            }
        }
    }
    }
    }
    }
        }
    }
    if (adaptive.isExpanded) {
        PermanentNavigationDrawer(
            drawerContent = {
                PermanentDrawerSheet(
                    modifier = Modifier.width(DrawerSheetWidth),
                    drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    drawerContentColor = MaterialTheme.colorScheme.onSurface,
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) {
                    drawerInnerContent(true)
                }
            },
            content = { mainScaffoldContent(adaptive.isExpanded) }
        )
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            // In Swipe Spaces the closed drawer must not race the horizontal
            // browser pager. The normal menu opens it, and an open drawer can
            // still be swiped closed. Other destinations retain their gestures.
            gesturesEnabled = !showDrawerGuideOverlay && !browserState.isSelectionMode &&
                !drawerState.isAnimationRunning &&
                (drawerState.isOpen || backStack?.destination?.route != RootRoute.BROWSER ||
                    settings?.dualMode != true),
            scrimColor = drawerScrimColor,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.widthIn(max = DrawerSheetWidth),
                    drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    drawerContentColor = MaterialTheme.colorScheme.onSurface,
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) {
                    drawerInnerContent(drawerState.currentValue == DrawerValue.Open || drawerState.targetValue == DrawerValue.Open)
                }
            },
            content = { mainScaffoldContent(adaptive.isExpanded) }
        )
    }
}

@Composable
private fun DrawerTabRow(
    tab: DrawerTab,
    selected: Boolean,
    onSelected: () -> Unit,
    onLongClick: (() -> Unit)?,
    menuExpanded: Boolean,
    onMenuDismiss: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    onTouchBounds: ((LayoutCoordinates) -> Unit)? = null,
    onLabelBounds: ((LayoutCoordinates) -> Unit)? = null
) {
    Box(modifier.fillMaxWidth()) {
        val tabTitle = stringResource(tab.titleRes)
        CustomNavigationDrawerItem(
            selected = selected,
            onSelected = onSelected,
            onLongClick = onLongClick,
            icon = tab.icon,
            text = tabTitle,
            onTouchBounds = onTouchBounds,
            onLabelBounds = onLabelBounds
        )
        DropdownMenuPopup(
            expanded = menuExpanded,
            onDismissRequest = onMenuDismiss
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = 1)
            ) {
                DropdownMenuItem(
                    text = {
                        Text(
                            if (tab.mandatory) stringResource(R.string.library_drawer_cannot_remove, tabTitle)
                            else stringResource(R.string.library_drawer_remove_tab, tabTitle)
                        )
                    },
                    trailingIcon = { Icon(AppSymbols.Delete, null, Modifier.size(20.dp)) },
                    enabled = !tab.mandatory,
                    onClick = onRemove
                )
            }
        }
    }
}
